import { z } from "zod";
import { completion, type ToolResult } from "./protocol.ts";
import { readJson } from "./http.ts";
import { activeStandConnections, readStandConnectionKey } from "./stand-connections.ts";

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

async function activePolzaSearchConnection() {
  const {revision, items} = await activeStandConnections();
  const connection = items.find(({baseUrl}) => baseUrl === polzaBaseUrl);
  if (!connection || !revision) return null;
  return {connection, apiKey:await readStandConnectionKey(revision, connection.id)};
}

export function polzaSearchAvailable(items:{baseUrl:string}[]) {
  return items.some(({baseUrl}) => baseUrl === polzaBaseUrl);
}

export async function searchWithPolza(query:unknown, signal:AbortSignal):Promise<ToolResult> {
  if (typeof query !== "string" || !query.trim() || query.length > 2000)
    return failed("Web search requires a query of 1 to 2000 characters.");

  try {
    const active = await activePolzaSearchConnection();
    if (!active) return failed("Configure an active Polza connection under Model → External connections to use web search.");
    const {connection, apiKey} = active;
    if (!apiKey) return failed("The active Polza connection key is unavailable.");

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
    signal.throwIfAborted();
    const response = await fetch(polzaBaseUrl + "/chat/completions", {
      method:"POST", headers:{Authorization:"Bearer " + apiKey, "Content-Type":"application/json"},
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
