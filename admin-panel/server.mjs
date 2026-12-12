import { readFile } from "node:fs/promises";
import { createServer } from "node:http";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { activeStandModelLabels, checkStandConnection, checkStandConnectionDraft, saveStandConnection, standConnectionState } from "./stand-connections.mjs";
import { souzChats } from "./souz-chat.mjs";
import { polzaSearchAvailable, webSearchTool } from "./web-search.mjs";
import { demoTrainTool } from "./demo-trains.mjs";

const panelDir = fileURLToPath(new URL(".", import.meta.url));
const demoDir = process.env.DEMO_DIR || join(panelDir, "../docs/proposals/admin-panel-demo");
const testersFile = process.env.PANEL_STATE || join(panelDir, ".testers.json");
const port = Number(process.env.PANEL_PORT || 18116);
const backend = process.env.SOUZ_BACKEND_URL || "http://127.0.0.1:8080";
const proxyToken = process.env.SOUZ_BACKEND_PROXY_TOKEN;
const keyProviders = ["openai", "anthropic", "qwen", "ai_tunnel"];
const userSettingFields = [
  "defaultModel", "temperature", "locale", "timeZone", "systemPrompt", "enabledTools", "showToolEvents",
  "streamingMessages", "narrateSteps", "intermediateMessages", "interfaceLanguage", "requestTimeoutMillis",
  "useFewShotExamples", "mcp", "disabledSkills",
];
const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
const hosts = new Set(["localhost:" + port, "127.0.0.1:" + port]);
const mime = {html:"text/html; charset=utf-8", css:"text/css; charset=utf-8",
  js:"text/javascript; charset=utf-8", svg:"image/svg+xml"};

if (!proxyToken) throw new Error("SOUZ_BACKEND_PROXY_TOKEN is required.");

function addTester(testers, tester) {
  if (typeof tester?.id !== "string" || tester.id !== tester.id.trim() ||
      !/^[\x20-\x7e\xa0-\xff]{1,256}$/.test(tester.id) ||
      typeof tester.label !== "string" || !tester.label.trim())
    throw new Error("Panel testers require a valid Souz user ID and a display name.");
  testers.set(tester.id, {id:tester.id, label:tester.label});
}

const testers = new Map();
try {
  for (const tester of JSON.parse(await readFile(testersFile, "utf8"))) addTester(testers, tester);
} catch (error) {
  if (error.code !== "ENOENT") throw error;
}
const configuredTester = process.env.PANEL_DEFAULT_TESTER_ID?.trim();
if (configuredTester) addTester(testers, {
  id: configuredTester,
  label: process.env.PANEL_DEFAULT_TESTER_NAME?.trim() || "Test user",
});
const defaultTester = configuredTester ? testers.get(configuredTester) : testers.values().next().value;
if (!defaultTester) throw new Error("Configure PANEL_DEFAULT_TESTER_ID or supply a tester registry via PANEL_STATE.");

class RequestError extends Error {
  constructor(status, code, detail) {
    super(code);
    this.status = status;
    this.detail = detail;
  }
}
async function souz(tester, path, method = "GET", body, timeout = 90000) {
  const headers = {"X-User-Id": tester.id, "X-Souz-Proxy-Auth": proxyToken};
  if (body) headers["Content-Type"] = "application/json";
  const response = await fetch(backend + path, {method, headers,
    body:body && JSON.stringify(body), signal:AbortSignal.timeout(timeout), redirect:"error"});
  if (response.status === 204) return null;
  const data = await response.json();
  if (!response.ok) {
    const detail = ["/v1/me/settings", "/v1/me/settings/mcp/check"].includes(path) && response.status === 400
      ? data.error?.message : undefined;
    throw new RequestError(response.status, data.error?.code || "backend_rejected_request", detail);
  }
  return data;
}

const chatSockets = souzChats(backend, (tester, chatId) =>
  souz(tester, "/v1/chats/" + chatId + "/messages?limit=1", "GET", undefined, 8000), RequestError);

async function requestJson(request, maxBytes = 32768) {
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
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    if (!body || Array.isArray(body) || typeof body !== "object") throw new Error();
    return body;
  } catch {
    throw new RequestError(400, "invalid_json");
  }
}
function respond(response, status, data) {
  response.writeHead(status, {"Content-Type":"application/json; charset=utf-8"});
  response.end(JSON.stringify(data));
}

async function seedHistory(tester, chatId, entries) {
  if (!Array.isArray(entries) || entries.length > 2 || !entries.every((entry) =>
    entry && ["user","assistant"].includes(entry.role) && uuid.test(entry.requestId) &&
    typeof entry.text === "string" && entry.text.length > 0 && entry.text.length <= 3000))
    throw new RequestError(400, "invalid_history");
  for (const entry of entries) {
    await chatSockets.send(tester, chatId, {kind:"history.append", requestId:entry.requestId,
      payload:{role:entry.role, content:{type:"text", source:"text", text:entry.text}}});
  }
}

async function api(request, url) {
  const {pathname} = url;
  const method = request.method;
  if (pathname === "/api/testers") {
    if (method === "GET") return {items:[...testers.values()]};
    throw new RequestError(405, "method_not_allowed");
  }
  const tester = testers.get(url.searchParams.get("owner") || defaultTester.id);
  if (!tester) throw new RequestError(404, "unknown_tester");
  if (pathname === "/api/stand-connections/check" && method === "POST")
    return checkStandConnectionDraft(await requestJson(request), tester.id);
  const standConnection = pathname.match(/^\/api\/stand-connections(?:\/([a-f0-9-]{36})(\/check)?)?$/);
  if (standConnection) {
    const [, id, check] = standConnection;
    if (check && method === "POST") return checkStandConnection(id);
    if (method === "GET" && !id) return standConnectionState();
    if (!check && ((method === "POST" && !id) || (["PUT", "DELETE"].includes(method) && id))) {
      const body = method === "DELETE" ? undefined : await requestJson(request);
      return saveStandConnection(method, id, body, tester.id);
    }
    throw new RequestError(405, "method_not_allowed");
  }
  if (method === "GET" && pathname === "/api/bootstrap") {
    const [data, labels, polzaWebSearch] = await Promise.all([
      souz(tester, "/v1/bootstrap"), activeStandModelLabels(), polzaSearchAvailable(),
    ]);
    const models = data.capabilities.models;
    return {
      user: tester,
      settings: Object.fromEntries(userSettingFields.map((field) => [field, data.settings[field]])),
      tools: data.capabilities.tools.map(({name}) => name),
      features: {showToolEvents:data.features.toolEvents, streamingMessages:data.features.streamingMessages, polzaWebSearch},
      models: models.filter((model) => model.serverManagedKey || model.userManagedKey)
        .map(({provider, model, serverManagedKey, userManagedKey}) => ({
          provider, model, serverManagedKey, userManagedKey, label:labels.get(model),
        })),
      unavailableModels: models.filter((model) => !model.serverManagedKey && !model.userManagedKey)
        .map(({model}) => model),
    };
  }
  if (method === "GET" && pathname === "/api/provider-keys") {
    const {items} = await souz(tester, "/v1/me/provider-keys");
    return {providers:keyProviders, configured:items.filter(({configured}) => configured).map(({provider}) => provider)};
  }
  if (method === "GET" && pathname === "/api/settings") {
    const {settings} = await souz(tester, "/v1/me/settings", "GET", undefined, 3000);
    const {temperature, systemPrompt, enabledTools, mcp} = settings;
    return {temperature, systemPrompt, enabledTools,
      mcp: Object.entries(mcp ?? {}).map(([name, {enabled}]) => ({name, enabled}))};
  }
  if (method === "POST" && pathname === "/api/mcp/check") {
    return souz(tester, "/v1/me/settings/mcp/check", "POST", await requestJson(request), 15000);
  }
  const provider = pathname.match(/^\/api\/provider-keys\/([a-z_]+)$/)?.[1];
  if (keyProviders.includes(provider)) {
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
    const {defaultModel, systemPrompt, locale, timeZone} = body;
    if (defaultModel !== undefined && (typeof defaultModel !== "string" || defaultModel.length > 128) ||
        systemPrompt !== undefined && (typeof systemPrompt !== "string" || systemPrompt.length > 6000) ||
        locale !== undefined && (typeof locale !== "string" || locale.length > 32) ||
        timeZone !== undefined && (typeof timeZone !== "string" || timeZone.length > 80))
      throw new RequestError(400, "invalid_settings");
    if (systemPrompt !== undefined && !systemPrompt.trim())
      throw new RequestError(400, "blank_system_prompt");
    const changes = Object.fromEntries(userSettingFields.filter((field) => Object.hasOwn(body, field))
      .map((field) => [field, body[field]]));
    const {settings} = await souz(tester, "/v1/me/settings", "PATCH", changes);
    return {settings:Object.fromEntries(userSettingFields.map((field) => [field, settings[field]]))};
  }
  if (method === "POST" && pathname === "/api/chats") {
    const {requestId, title, history = [], demoTrains = false, webSearch = false} = await requestJson(request);
    if (typeof requestId !== "string" || !uuid.test(requestId) || typeof title !== "string" || title.length > 160 ||
        typeof demoTrains !== "boolean" || typeof webSearch !== "boolean")
      throw new RequestError(400, "invalid_chat_request");
    const tools = demoTrains ? [demoTrainTool] : webSearch ? [webSearchTool] : [];
    const data = await souz(tester, "/v1/chats", "POST", {
      userId:tester.id, requestId, clientType:"backend", title, tools,
    });
    await seedHistory(tester, data.chat.id, history);
    return {id:data.chat.id};
  }
  const chat = pathname.match(/^\/api\/chats\/([0-9a-f-]{36})\/(messages|events|history|cancel-active|executions\/([0-9a-f-]{36}))$/);
  if (!chat || !uuid.test(chat[1])) throw new RequestError(404, "not_found");
  const path = "/v1/chats/" + chat[1] + "/" + chat[2];
  if (method === "GET" && chat[3] && uuid.test(chat[3])) return souz(tester, path, "GET", undefined, 6000);
  if (method === "GET" && (chat[2] === "events" || chat[2] === "messages")) {
    const cursor = url.searchParams.get("afterSeq");
    if (cursor !== null && !/^\d{1,16}$/.test(cursor)) throw new RequestError(400, "invalid_cursor");
    const limit = url.searchParams.get("limit");
    if (limit !== null && !/^[1-9]\d{0,2}$/.test(limit)) throw new RequestError(400, "invalid_limit");
    const paging = new URLSearchParams();
    if (cursor !== null) paging.set("afterSeq", cursor);
    if (limit !== null) paging.set("limit", limit);
    const page = await souz(tester, path + (paging.size ? "?" + paging : ""));
    if (chat[2] === "messages") return page;
    const threadId = url.searchParams.get("threadId");
    let threadStatus;
    if (threadId !== null) {
      if (!uuid.test(threadId)) throw new RequestError(400, "invalid_thread");
      threadStatus = await souz(tester, "/v1/chats/" + chat[1] + "/threads/" + threadId + "?clientType=backend",
        "GET", undefined, 2500).catch(() => undefined);
      if (threadStatus?.alive) void chatSockets.resume(tester, chat[1], Math.min(Number(cursor), Number.MAX_SAFE_INTEGER),
        threadId, url.searchParams.get("webSearch") === "true")
        .catch(() => {});
    }
    return {...page, threadStatus, clientEvents:chatSockets.events(tester, chat[1])};
  }
  if (method === "POST" && chat[2] === "history") {
    const {history} = await requestJson(request);
    await seedHistory(tester, chat[1], history);
    return {};
  }
  if (method === "POST" && chat[2] === "cancel-active") {
    if (!request.headers["content-type"]) return souz(tester, path, "POST");
    const {threadId, requestId} = await requestJson(request);
    if (typeof threadId !== "string" || !uuid.test(threadId) || typeof requestId !== "string" || !uuid.test(requestId))
      throw new RequestError(400, "invalid_cancel_request");
    return chatSockets.send(tester, chat[1], {kind:"thread.cancel", threadId, requestId});
  }
  if (method === "POST" && chat[2] === "messages") {
    const {content, model, clientMessageId, options:preferences, transport, webSearch = false} = await requestJson(request);
    if (typeof content !== "string" || !content.trim() || content.length > 3000 ||
        typeof clientMessageId !== "string" || !uuid.test(clientMessageId) ||
        typeof model !== "string" || model.length > 128 || typeof webSearch !== "boolean")
      throw new RequestError(400, "invalid_message");
    if (transport === "websocket") {
      const {thread} = await chatSockets.send(tester, chat[1], {
        kind:"message.submit", requestId:clientMessageId,
        payload:{
          device:{userId:tester.id, deviceId:"souz-admin-panel", deviceType:"unknown", capabilities:[]},
          content:{type:"text", source:"text", text:content},
          meta:{model, locale:preferences?.locale, timeZone:preferences?.timeZone},
        },
      }, webSearch);
      return {execution:{id:thread.id}};
    }
    const options = {model, temperature:preferences?.temperature, locale:preferences?.locale, timeZone:preferences?.timeZone,
      systemPrompt:preferences?.systemPrompt};
    return souz(tester, path, "POST", {content, options, clientMessageId});
  }
  throw new RequestError(405, "method_not_allowed");
}

const server = createServer(async (request, response) => {
  response.setHeader("Cache-Control", "no-store");
  response.setHeader("X-Content-Type-Options", "nosniff");
  try {
    if (!hosts.has(request.headers.host)) throw new RequestError(403, "local_host_required");
    const origin = "http://" + request.headers.host;
    const url = new URL(request.url, origin);
    if (url.origin !== origin) throw new RequestError(403, "local_host_required");
    if (request.method !== "GET" && request.headers.origin !== origin)
      throw new RequestError(403, "local_origin_required");
    if (url.pathname.startsWith("/api/")) {
      respond(response, 200, await api(request, url));
      return;
    }
    if (request.method !== "GET") throw new RequestError(405, "method_not_allowed");
    const name = url.pathname === "/" || url.pathname === "/review.html" ? "review.html" : url.pathname.slice(1);
    if (!/^[a-z][a-z0-9.-]*\.(html|css|js|svg)$/.test(name)) throw new RequestError(404, "not_found");
    const panelScript = ["live-scenarios.js", "manual-chat.js", "stand-connections.js"].includes(name);
    let file = await readFile(join(panelScript ? panelDir : demoDir, name));
    if (name === "review.html") {
      const owner = testers.get(url.searchParams.get("owner")) ?? defaultTester;
      const ownerAttribute = owner.id.replaceAll("&", "&amp;").replaceAll('"', "&quot;").replaceAll("<", "&lt;");
      file = file.toString().replace("data-workspace-preview", () => 'data-workspace-preview data-local-owner="' + ownerAttribute + '"')
        .replace('<script src="review.js', '<script src="/live-scenarios.js" defer></script>\n    <script src="/stand-connections.js" defer></script>\n    <script src="/manual-chat.js" defer></script>\n    <script src="review.js');
    }
    response.writeHead(200, {"Content-Type":mime[name.split(".").at(-1)]});
    response.end(file);
  } catch (error) {
    if (error instanceof RequestError) respond(response, error.status, {error:error.message, detail:error.detail});
    else if (error.code === "ENOENT") respond(response, 404, {error:"not_found"});
    else respond(response, 502, {error:"backend_unavailable"});
  }
});
server.listen(port, process.env.PANEL_HOST || "127.0.0.1", () => console.log("Local Souz panel ready on port " + port));
