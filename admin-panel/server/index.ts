import { z } from "zod";
import { resolve } from "node:path";
import { activeStandModelLabels, connectionReceipt, connectionState, cancellation, createChat, errorCode, events, execution, failure, messages, settings, settingsPatch,
  submitMessage, uuidPattern as uuid, tester as testerSchema, threadStatus as statusSchema, type Tester, type Bootstrap } from "../shared/panel.ts";
import { souzBootstrap } from "./protocol.ts";
import { readFile } from "node:fs/promises";
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { RequestError, panelOrigins, readJson } from "./http.ts";
import { deleteSearch, readSearch, searchAvailable } from "./search-settings.ts";
import { souzChats } from "./souz-chat.ts";
import { checkSearch, configureSearch, webSearchTool } from "./web-search.ts";
import { demoTrainTool } from "./demo-trains.ts";

const panelDir = resolve(import.meta.dirname, import.meta.filename.endsWith(".ts") ? ".." : "../..");
const publicDir = resolve(panelDir, "dist/public");
const testersFile = process.env.PANEL_STATE || resolve(panelDir, ".testers.json");
const port = Number(process.env.PANEL_PORT || 18116);
const backend = process.env.SOUZ_BACKEND_URL || "http://127.0.0.1:8080";
const proxyToken = process.env.SOUZ_BACKEND_PROXY_TOKEN;
const keyProviders = ["openai", "anthropic", "qwen", "ai_tunnel"];
const origins = panelOrigins(port, process.env.PANEL_PUBLIC_ORIGIN);
const mime:Record<string,string> = {html:"text/html; charset=utf-8", css:"text/css; charset=utf-8",
  js:"text/javascript; charset=utf-8", svg:"image/svg+xml"};
const assetPath = /^\/(?:assets\/[\w-]+\.(?:css|js|svg)|images\/[\w-]+\.svg)$/;

if (!proxyToken) throw new Error("SOUZ_BACKEND_PROXY_TOKEN is required.");

const testers = new Map<string, Tester>();
function addTester(tester:Tester) {
  if (tester.id !== tester.id.trim() ||
      !/^[\x20-\x7e\xa0-\xff]{1,256}$/.test(tester.id) ||
      !tester.label.trim())
    throw new Error("Panel testers require a valid Souz user ID and a display name.");
  testers.set(tester.id, tester);
}

try {
  for (const tester of z.array(testerSchema).parse(JSON.parse(await readFile(testersFile, "utf8")))) addTester(tester);
} catch (error) {
  if (errorCode(error) !== "ENOENT") throw error;
}
const configuredTester = process.env.PANEL_DEFAULT_TESTER_ID?.trim();
if (configuredTester) addTester({
  id: configuredTester,
  label: process.env.PANEL_DEFAULT_TESTER_NAME?.trim() || "Test user",
});
const defaultTester = configuredTester ? testers.get(configuredTester) : testers.values().next().value;
if (!defaultTester) throw new Error("Configure PANEL_DEFAULT_TESTER_ID or supply a tester registry via PANEL_STATE.");

async function souz(tester:Pick<Tester,"id">, path:string, method = "GET", body?:object, timeout = 90000, signal?:AbortSignal) {
  const headers:Record<string,string> = {"X-User-Id":tester.id, "X-Souz-Proxy-Auth":proxyToken!};
  if (body) headers["Content-Type"] = "application/json";
  const deadline = AbortSignal.timeout(timeout);
  const response = await fetch(backend + path, {method, headers,
    body:body && JSON.stringify(body), signal:signal ? AbortSignal.any([deadline, signal]) : deadline, redirect:"error"});
  if (response.status === 204) return null;
  const data = await readJson(response, 8 * 1024 * 1024);
  if (!response.ok) {
    const problem = z.object({error:failure}).safeParse(data).data?.error;
    if (response.status === 400 && (problem?.code === "invalid_request" || problem?.code === "saved_model_unavailable") &&
        ["/v1/bootstrap", "/v1/me/settings"].includes(path)) {
      const missing = /^Unknown configured model: ([^\r\n]{1,128})\.$/.exec(problem.message ?? "")?.[1];
      if (missing) throw new RequestError(400, "saved_model_unavailable", missing);
    }
    const detail = ["/v1/me/settings", "/v1/me/settings/mcp/check"].includes(path) && response.status === 400
      ? problem?.message : undefined;
    throw new RequestError(response.status, problem?.code || "backend_rejected_request", detail);
  }
  return data;
}

const chatSockets = souzChats(backend, (tester, chatId) =>
  souz(tester, "/v1/chats/" + chatId + "/messages?limit=1", "GET", undefined, 8000));

async function requestJson(request:IncomingMessage, maxBytes = 32768) {
  if (request.headers["content-type"]?.split(";")[0] !== "application/json")
    throw new RequestError(415, "json_required");
  let length = 0;
  const chunks = [];
  for await (const chunk of request) {
    length += chunk.length;
    if (length > maxBytes) throw new RequestError(413, "body_too_large");
    chunks.push(chunk);
  }
  try {
    return z.record(z.string(), z.unknown()).parse(JSON.parse(Buffer.concat(chunks).toString("utf8")));
  } catch {
    throw new RequestError(400, "invalid_json");
  }
}
function respond(response:ServerResponse, status:number, data:unknown) {
  response.writeHead(status, {"Content-Type":"application/json; charset=utf-8"});
  response.end(JSON.stringify(data));
}

async function api(request:IncomingMessage, url:URL, signal:AbortSignal) {
  const {pathname} = url;
  const method = request.method ?? "";
  if (pathname === "/api/testers") {
    if (method === "GET") return {items:[...testers.values()]};
    throw new RequestError(405, "method_not_allowed");
  }
  const tester = testers.get(url.searchParams.get("owner") || defaultTester!.id);
  if (!tester) throw new RequestError(404, "unknown_tester");
  const read = (path:string, timeout?:number) => souz(tester, path, "GET", undefined, timeout, signal);
  if (pathname === "/api/search/check" && method === "POST")
    return checkSearch(tester.id, await requestJson(request), signal);
  if (pathname === "/api/search") {
    if (method === "GET") {
      const current = await readSearch(tester.id);
      return {modelId:current?.modelId, disableThinking:current?.disableThinking};
    }
    if (method === "DELETE") {
      await deleteSearch(tester.id);
      return {};
    }
    if (method === "PUT") return configureSearch(tester.id, await requestJson(request));
    throw new RequestError(405, "method_not_allowed");
  }
  const connections = "/v1/me/model-connections";
  const listConnections = async () => connectionState.parse(await read(connections));
  if (pathname === "/api/model-connections/check" && method === "POST") {
    const checked = await souz(tester, connections + "/check", method, await requestJson(request), 30_000, signal);
    return connectionReceipt.parse(checked);
  }
  const match = pathname.match(/^\/api\/model-connections(?:\/([a-f0-9-]{36})(\/check)?)?$/);
  if (match) {
    const [, id, check] = match;
    if (method === "GET" && !id) return listConnections();
    if (method === "POST" && (!id || check) || (method === "PUT" || method === "DELETE") && id && !check) {
      const body = method === "DELETE" || check ? undefined : await requestJson(request);
      if (body && !connectionReceipt.safeParse(body).success) throw new RequestError(400, "connection_check_required");
      await souz(tester, connections + (id ? "/" + id : "") + (check ?? ""), method, body, 30_000, signal);
      return {};
    }
    throw new RequestError(405, "method_not_allowed");
  }
  if (method === "GET" && pathname === "/api/bootstrap") {
    const [data, {items}, polzaWebSearch] = await Promise.all([
      read("/v1/bootstrap").then(value => souzBootstrap.parse(value)), listConnections(), searchAvailable(tester.id),
    ]);
    const models = data.capabilities.models;
    const labels = activeStandModelLabels(items);
    return {
      user: tester,
      settings: data.settings,
      tools: data.capabilities.tools.map(({name}) => name),
      features: {showToolEvents:data.features.toolEvents, streamingMessages:data.features.streamingMessages, polzaWebSearch},
      models: models.filter((model) => model.serverManagedKey || model.userManagedKey)
        .map(({model}) => ({model, label:labels.get(model)})),
      unavailableModels: models.filter((model) => !model.serverManagedKey && !model.userManagedKey)
        .map(({model}) => model),
    } satisfies Bootstrap;
  }
  if (method === "GET" && pathname === "/api/provider-keys") {
    const {items} = z.object({items:z.array(z.object({configured:z.boolean(), provider:z.string()}))})
      .parse(await read("/v1/me/provider-keys"));
    return {providers:keyProviders, configured:items.filter(({configured}) => configured).map(({provider}) => provider)};
  }
  if (method === "GET" && pathname === "/api/settings") {
    const {settings:snapshot} = z.object({settings}).parse(await read("/v1/me/settings", 3000));
    const {temperature, systemPrompt, enabledTools, mcp} = snapshot;
    return {temperature, systemPrompt, enabledTools,
      mcp: Object.entries(mcp).map(([name, {enabled}]) => ({name, enabled}))};
  }
  if (method === "POST" && pathname === "/api/mcp/check") {
    return souz(tester, "/v1/me/settings/mcp/check", "POST", await requestJson(request), 15000, signal);
  }
  const provider = pathname.match(/^\/api\/provider-keys\/([a-z_]+)$/)?.[1];
  if (provider && keyProviders.includes(provider)) {
    const path = "/v1/me/provider-keys/" + provider;
    if (method === "DELETE") {
      await souz(tester, path, method);
      return {configured:false};
    }
    if (method === "PUT") {
      const {apiKey} = await requestJson(request);
      if (typeof apiKey !== "string" || !apiKey.trim() || apiKey.length > 4096)
        throw new RequestError(400, "invalid_provider_key");
      await souz(tester, path, method, {apiKey});
      return {configured:true};
    }
  }
  if (method === "PATCH" && pathname === "/api/settings") {
    const body = await requestJson(request, 512 * 1024);
    const changes = settingsPatch.safeParse(body);
    if (!changes.success) throw new RequestError(400, "invalid_settings");
    const {systemPrompt} = changes.data;
    if (systemPrompt !== undefined && !systemPrompt.trim())
      throw new RequestError(400, "blank_system_prompt");
    return z.object({settings}).parse(await souz(tester, "/v1/me/settings", "PATCH", changes.data));
  }
  if (method === "POST" && pathname === "/api/chats") {
    const input = createChat.safeParse(await requestJson(request));
    if (!input.success) throw new RequestError(400, "invalid_chat_request");
    const {requestId, title, demoTrains, webSearch} = input.data;
    const tools = demoTrains ? [demoTrainTool] : webSearch && await searchAvailable(tester.id) ? [webSearchTool] : [];
    const data = await souz(tester, "/v1/chats", "POST", {
      userId:tester.id, requestId, clientType:"backend", title, tools,
    });
    return z.object({chat:z.object({id:z.string()})}).parse(data).chat;
  }
  const chat = pathname.match(/^\/api\/chats\/([0-9a-f-]{36})\/(messages|events|cancel-active|executions\/([0-9a-f-]{36}))$/);
  if (!chat || !uuid.test(chat[1])) throw new RequestError(404, "not_found");
  const path = "/v1/chats/" + chat[1] + "/" + chat[2];
  if (method === "GET" && chat[3] && uuid.test(chat[3])) return execution.parse(await read(path, 6000));
  if (method === "GET" && (chat[2] === "events" || chat[2] === "messages")) {
    const cursor = url.searchParams.get("afterSeq");
    if (cursor !== null && !/^\d{1,16}$/.test(cursor)) throw new RequestError(400, "invalid_cursor");
    const limit = url.searchParams.get("limit");
    if (limit !== null && !/^[1-9]\d{0,2}$/.test(limit)) throw new RequestError(400, "invalid_limit");
    const paging = new URLSearchParams();
    if (cursor !== null) paging.set("afterSeq", cursor);
    if (limit !== null) paging.set("limit", limit);
    const page = await read(path + (paging.size ? "?" + paging : ""), chat[2] === "events" ? 8000 : 30000);
    if (chat[2] === "messages") return messages.parse(page);
    const threadId = url.searchParams.get("threadId");
    let threadStatus;
    if (threadId !== null) {
      if (!uuid.test(threadId)) throw new RequestError(400, "invalid_thread");
      threadStatus = await read("/v1/chats/" + chat[1] + "/threads/" + threadId + "?clientType=backend",
        2500).then(value => statusSchema.parse(value)).catch(() => undefined);
      if (threadStatus?.alive) void chatSockets.resume(tester, chat[1], Math.min(Number(cursor), Number.MAX_SAFE_INTEGER),
        threadId, url.searchParams.get("webSearch") === "true")
        .catch(() => {});
    }
    return {...events.parse(page), threadStatus, clientEvents:chatSockets.events(tester, chat[1], url.searchParams.get("afterClientEvent"))};
  }
  if (method === "POST" && chat[2] === "cancel-active") {
    const input = cancellation.safeParse(await requestJson(request));
    if (!input.success) throw new RequestError(400, "invalid_cancel_request");
    return chatSockets.send(tester, chat[1], {kind:"thread.cancel", ...input.data});
  }
  if (method === "POST" && chat[2] === "messages") {
    const input = submitMessage.safeParse(await requestJson(request));
    if (!input.success) throw new RequestError(400, "invalid_message");
    const {content, model, clientMessageId, options:preferences, webSearch = false} = input.data;
    const {thread} = await chatSockets.send(tester, chat[1], {
      kind:"message.submit", requestId:clientMessageId,
      payload:{
        device:{userId:tester.id, deviceId:"souz-admin-panel", deviceType:"unknown", capabilities:[]},
        content:{type:"text", source:"text", text:content},
        meta:{model, locale:preferences?.locale, timeZone:preferences?.timeZone},
      },
    }, webSearch);
    if (!thread) throw new RequestError(502, "chat_socket_unavailable");
    return {execution:{id:thread.id}};
  }
  throw new RequestError(405, "method_not_allowed");
}

const server = createServer(async (request, response) => {
  response.setHeader("Cache-Control", "no-store");
  response.setHeader("X-Content-Type-Options", "nosniff");
  try {
    const origin = origins.get(request.headers.host ?? "");
    if (!origin) throw new RequestError(403, "local_host_required");
    const url = new URL(request.url ?? "/", origin);
    if (url.origin !== origin) throw new RequestError(403, "local_host_required");
    if (request.method !== "GET" && request.headers.origin !== origin)
      throw new RequestError(403, "local_origin_required");
    if (url.pathname.startsWith("/api/")) {
      const controller = new AbortController();
      response.once("close", () => controller.abort());
      const data = await api(request, url, controller.signal);
      if (!response.destroyed) respond(response, 200, data);
      return;
    }
    if (request.method !== "GET") throw new RequestError(405, "method_not_allowed");
    const isEntry = url.pathname === "/" || url.pathname === "/index.html";
    if (!isEntry && !assetPath.test(url.pathname)) throw new RequestError(404, "not_found");
    const name = isEntry ? "index.html" : url.pathname.slice(1);
    let file:Buffer|string = await readFile(resolve(publicDir, name));
    if (isEntry) {
      const owner = testers.get(url.searchParams.get("owner") ?? "") ?? defaultTester!;
      const ownerAttribute = owner.id.replaceAll("&", "&amp;").replaceAll('"', "&quot;").replaceAll("<", "&lt;");
      file = file.toString().replace("__PANEL_OWNER__", () => ownerAttribute);
    }
    response.writeHead(200, {"Content-Type":mime[name.split(".").at(-1)!]});
    response.end(file);
  } catch (error) {
    if (response.destroyed) return;
    if (error instanceof RequestError) respond(response, error.status, {error:error.message, detail:error.detail});
    else if (errorCode(error) === "ENOENT") respond(response, 404, {error:"not_found"});
    else respond(response, 502, {error:"backend_unavailable"});
  }
});
function shutdown() {
  if (!server.listening) return;
  server.close();
  chatSockets.close();
  // Give current writes time to finish within Compose's default ten-second stop window.
  setTimeout(() => server.closeAllConnections(), 6_000).unref();
  setTimeout(() => process.exit(1), 8_000).unref();
}
process.once("SIGTERM", shutdown);
process.once("SIGINT", shutdown);
server.listen(port, process.env.PANEL_HOST || "127.0.0.1", () => console.log("Local Souz panel ready on port " + port));
