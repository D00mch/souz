import { createHmac, randomBytes, timingSafeEqual } from "node:crypto";
import { z } from "zod";
import { connectionReceipt } from "../shared/panel.ts";
import { completion, type ToolResult } from "./protocol.ts";
import { readJson, RequestError } from "./http.ts";
import { readSearch, saveSearch, searchDraft, type SearchSettings } from "./search-settings.ts";

const polzaBaseUrl = "https://polza.ai/api/v1";

// Match the public Bruno collection so its chats can share this Skill with the panel.
export const webSearchTool = {
  name:"web.search",
  description:"Search the web and return source documents.",
  parameters:{type:"object", properties:{query:{type:"string"}}, required:["query"]},
};

function failed(message:string):ToolResult {
  return {status:"failed", error:{code:"web_search_failed", message}};
}

const citation = z.object({url:z.string(), content:z.string(), title:z.unknown().optional()});
const nestedCitation = z.object({url_citation:citation});
function sourceDocuments(annotations:unknown[] = []) {
  const documents = new Map<string, {url:string, text:string, title?:string}>();
  for (const annotation of annotations) {
    const nested = nestedCitation.safeParse(annotation);
    const source = nested.success ? nested.data.url_citation : citation.safeParse(annotation).data;
    if (!source) continue;
    const url = URL.parse(source.url);
    const text = source.content.trim().slice(0, 2000);
    if (!url || url.href.length > 2048 || !["http:", "https:"].includes(url.protocol) || url.username || url.password || !text) continue;
    if (documents.has(url.href)) continue;
    const title = typeof source.title === "string" ? source.title.trim().slice(0, 300) : "";
    documents.set(url.href, {url:url.href, text, title:title || undefined});
    if (documents.size === 5) break;
  }
  return [...documents.values()];
}

export async function searchWithPolza(owner:string, query:unknown, signal:AbortSignal):Promise<ToolResult> {
  const settings = await readSearch(owner).catch(() => null);
  if (!settings) return failed("Configure Polza web search under Skills.");
  return runPolzaSearch(settings, query, signal);
}

// Only the single panel process needs to verify pending checks. Keep no draft keys between requests.
const checkSecret = randomBytes(32);
function signCheck(owner:string, draft:SearchSettings, expires:number) {
  return createHmac("sha256", checkSecret).update(JSON.stringify([owner, expires, draft])).digest();
}

function parseSearch(input:unknown) {
  const candidate = searchDraft.safeParse(input);
  if (!candidate.success) throw new RequestError(400, "invalid_search_settings");
  return candidate.data;
}

export async function checkSearch(owner:string, input:unknown, signal:AbortSignal) {
  const draft = parseSearch(input);
  const check = await runPolzaSearch(draft, "Kotlin official website", signal);
  if (check.status !== "succeeded") throw new RequestError(400, "search_check_failed");
  const expires = Date.now() + 5 * 60_000;
  return {receipt:expires + "." + signCheck(owner, draft, expires).toString("hex")};
}

export async function configureSearch(owner:string, input:unknown) {
  const draft = parseSearch(input);
  const receipt = connectionReceipt.safeParse(input).data?.receipt;
  const match = receipt?.match(/^(\d{13})\.([a-f0-9]{64})$/);
  if (!match || Number(match[1]) <= Date.now() ||
      !timingSafeEqual(signCheck(owner, draft, Number(match[1])), Buffer.from(match[2], "hex")))
    throw new RequestError(400, "connection_check_required");
  await saveSearch(owner, draft);
  return {modelId:draft.modelId, disableThinking:draft.disableThinking};
}

async function runPolzaSearch(connection:SearchSettings, query:unknown, signal:AbortSignal):Promise<ToolResult> {
  if (typeof query !== "string" || !query.trim() || query.length > 2000)
    return failed("Web search requires a query of 1 to 2000 characters.");

  try {
    const body:Record<string, unknown> = {
      model:connection.modelId,
      messages:[
        {role:"system", content:"Use web search to find sources for the query. Keep your reply brief and cite the sources."},
        {role:"user", content:query.trim()},
      ],
      web_search_options:{search_context_size:"low"},
      max_tokens:512,
      stream:false,
    };
    if (connection.disableThinking) body.thinking = {type:"disabled"};
    const response = await fetch(polzaBaseUrl + "/chat/completions", {
      method:"POST", headers:{Authorization:"Bearer " + connection.apiKey, "Content-Type":"application/json"},
      body:JSON.stringify(body), redirect:"error", signal:AbortSignal.any([signal, AbortSignal.timeout(35_000)]),
    });
    if (!response.ok) {
      await response.body?.cancel();
      return failed("Polza rejected the web search request (HTTP " + response.status + ").");
    }
    const payload = completion.parse(await readJson(response, 1024 * 1024));
    const documents = sourceDocuments(payload.choices?.[0]?.message?.annotations);
    if (!documents.length) return failed("Polza returned no source excerpts for this query and model.");
    return {status:"succeeded", result:{documents}};
  } catch (error) {
    if (error instanceof Error && error.name === "TimeoutError") return {status:"timed_out",
      error:{code:"web_search_failed", message:"The Polza web search request timed out."}};
    return failed("The panel could not complete the Polza web search request.");
  }
}
