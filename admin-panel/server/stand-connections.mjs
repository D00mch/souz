import { createCipheriv, createDecipheriv, createHmac, pbkdf2, randomBytes, randomUUID, timingSafeEqual } from "node:crypto";
import { mkdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { promisify } from "node:util";
import { modelUrlAllowed } from "./http.mjs";

const derive = promisify(pbkdf2);
const readingKeys = new Map();

const directory = process.env.PANEL_CONNECTIONS_DIR;
const secretDirectory = process.env.PANEL_CONNECTIONS_SECRET_DIR;
const revisionId = /^[a-f0-9]{32}$/;
const connectionId = /^[a-f0-9-]{36}$/;
const blank = "base";
const checkSecret = randomBytes(32);
const checkLifetime = 5 * 60 * 1000;
let saving = false;

async function readOptional(path) {
  try { return await readFile(path, "utf8"); }
  catch (error) {
    if (error.code !== "ENOENT") throw error;
    return "";
  }
}

async function manifest(revision) {
  if (revision === blank) return [];
  if (!revisionId.test(revision)) throw new Error("invalid_connection_revision");
  return JSON.parse(await readFile(join(directory, revision, "manifest.json"), "utf8"));
}

export async function activeStandConnections() {
  if (!directory || !secretDirectory) return {items:[]};
  const revision = (await readOptional(join(directory, "applied"))).trim();
  if (!revisionId.test(revision)) return {items:[]};
  try {
    return {revision, items:await manifest(revision)};
  } catch (error) {
    if (error.code === "ENOENT") return {items:[]};
    throw error;
  }
}

export async function activeStandModelLabels() {
  const {items} = await activeStandConnections();
  const labels = items.map(({modelId, baseUrl}) => modelId + " · " + new URL(baseUrl).host);
  return new Map(items.map(({alias}, index) => {
    const label = labels[index];
    return [alias, labels.indexOf(label) === labels.lastIndexOf(label) ? label : label + " · " + alias.slice(-8)];
  }));
}

export async function standConnectionState(retry = true) {
  if (!directory || !secretDirectory) return { enabled: false, items: [] };
  const applied = (await readOptional(join(directory, "applied"))).trim();
  if (applied === "external") return { enabled: false, items: [] };
  const revision = (await readOptional(join(directory, "current"))).trim() || blank;
  const stable = (await readOptional(join(directory, "stable"))).trim() || blank;
  let desired, active;
  try {
    desired = await manifest(revision);
    active = stable === revision ? desired : await manifest(stable);
  } catch (error) {
    // A successful startup may have removed an older snapshot while it was being read.
    if (retry && error.code === "ENOENT") return standConnectionState(false);
    throw error;
  }
  const pending = applied !== revision || stable !== revision;
  const failed = pending && applied === stable && (await readOptional(join(directory, "failed"))).trim() === revision;
  const items = desired.map((item) => ({
    ...item, pending: pending && !active.some(({id, version}) => id === item.id && version === item.version),
  }));
  for (const item of active) {
    if (!desired.some(({id}) => id === item.id)) items.push({...item, pending:true, pendingRemoval:true});
  }
  return {enabled:true, busy:saving || !applied, pending, failed, loadedRevision:applied, desiredRevision:revision, items};
}

function inputs(body) {
  const baseUrl = typeof body.baseUrl === "string" ? body.baseUrl.trim() : "";
  const modelId = typeof body.modelId === "string" ? body.modelId.trim() : "";
  const apiKey = typeof body.apiKey === "string" ? body.apiKey.trim() : "";
  let url;
  try { url = new URL(baseUrl); } catch { return { issue: "invalid_url" }; }
  if (baseUrl.length > 1024 || !["http:", "https:"].includes(url.protocol) ||
      url.username || url.password || url.search || url.hash ||
      /\/chat\/completions\/?$/.test(url.pathname))
    return { issue: "invalid_url" };
  if (!modelUrlAllowed(url)) return {issue:"https_required"};
  if (!modelId || modelId.length > 200 || /[\x00-\x20\x7f]/.test(modelId)) return { issue: "invalid_model" };
  if (!apiKey || apiKey.length > 4096 || /[^!-~]/.test(apiKey))
    return { issue: "invalid_key" };
  return { baseUrl: url.href.replace(/\/+$/, ""), modelId, apiKey, disableThinking: body.disableThinking === true };
}

async function probe(connection, apiKey) {
  if (!modelUrlAllowed(new URL(connection.baseUrl))) return "https_required";
  const tokenLimit = new URL(connection.baseUrl).hostname === "api.openai.com" ? "max_completion_tokens" : "max_tokens";
  const body = { model: connection.modelId, messages: [{role:"user", content:"Reply with OK."}], [tokenLimit]:32, stream:false };
  if (connection.disableThinking) body.thinking = {type:"disabled"};
  let response;
  try {
    response = await fetch(connection.baseUrl + "/chat/completions", {
      method:"POST", headers:{"Authorization":"Bearer " + apiKey, "Content-Type":"application/json"},
      body:JSON.stringify(body), redirect:"manual", signal:AbortSignal.timeout(20000),
    });
  } catch (error) {
    return error.name === "TimeoutError" ? "provider_timeout" : "provider_unreachable";
  }
  const statusIssue = ({
    401:"provider_key_rejected", 403:"provider_access_denied", 402:"provider_balance",
    404:"provider_model_missing", 429:"provider_rate_limit",
  })[response.status] ?? (response.status >= 500 ? "provider_unavailable" : "provider_rejected");
  // Cap the response before parsing. A successful HTTP status alone can be an error envelope.
  const reader = response.body?.getReader();
  if (!reader) return response.ok ? "provider_invalid_response" : statusIssue;
  const chunks = [];
  let size = 0;
  try {
    for (;;) {
      const {done, value} = await reader.read();
      if (done) break;
      size += value.length;
      if (size > 65536) {
        await reader.cancel();
        return response.ok ? "provider_invalid_response" : statusIssue;
      }
      chunks.push(Buffer.from(value));
    }
    const payload = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    if (payload.error) {
      const code = String(payload.error.code ?? "").toLowerCase();
      const message = typeof payload.error.message === "string" ? payload.error.message.toLowerCase() : "";
      if (/quota|balance|credit|billing/.test(code)) return "provider_balance";
      if (/model.*(not_found|unavailable)|unknown_model/.test(code) ||
          /model.*(not found|does not exist|not exist|invalid model)|unknown model/.test(message))
        return "provider_model_missing";
      return statusIssue;
    }
    if (!response.ok) return statusIssue;
    return payload.choices?.[0]?.message ? undefined : "provider_invalid_response";
  } catch (error) {
    if (error.name === "TimeoutError") return "provider_timeout";
    return response.ok ? "provider_invalid_response" : statusIssue;
  }
}

function signCheck(input, owner, expires) {
  return createHmac("sha256", checkSecret).update(JSON.stringify([owner, expires, input])).digest();
}

function hasValidCheck(receipt, input, owner) {
  if (typeof receipt !== "string" || !/^\d{13}\.[a-f0-9]{64}$/.test(receipt)) return false;
  const [expires, signature] = receipt.split(".");
  return Number(expires) >= Date.now() &&
    timingSafeEqual(signCheck(input, owner, Number(expires)), Buffer.from(signature, "hex"));
}

export async function checkStandConnectionDraft(body, owner) {
  const state = await standConnectionState();
  if (!state.enabled) return {issue:"connections_disabled"};
  if (state.busy) return {issue:"connection_in_progress"};
  const input = inputs(body);
  if (input.issue) return input;
  const issue = await probe(input, input.apiKey);
  if (issue) return {issue};
  const expires = Date.now() + checkLifetime;
  return {receipt:expires + "." + signCheck(input, owner, expires).toString("hex")};
}

async function keyPassword() {
  const path = join(secretDirectory, "master");
  let password = await readOptional(path);
  if (!password) {
    password = randomBytes(32).toString("hex");
    try { await writeFile(path, password, {flag:"wx", mode:0o600}); }
    catch (error) {
      if (error.code !== "EEXIST") throw error;
      password = await readFile(path, "utf8");
    }
  }
  if (!/^[a-f0-9]{64}$/.test(password)) throw new Error("invalid_connection_secret");
  return password;
}

async function writeKey(path, apiKey) {
  const nonce = randomBytes(16).toString("hex");
  const material = await derive(await keyPassword() + "-" + nonce, "", 100000, 48, "sha256");
  const cipher = createCipheriv("aes-256-cbc", material.subarray(0, 32), material.subarray(32));
  const encrypted = Buffer.concat([cipher.update(apiKey, "utf8"), cipher.final()]);
  const payload = encrypted.toString("base64").match(/.{1,64}/g).join("\n");
  await writeFile(path, nonce + "\n" + payload + "\n", {mode:0o600});
}

function keyFile(id) {
  return "PANEL_MODEL_KEY_" + id.replaceAll("-", "") + ".enc";
}

export function readStandConnectionKey(revision, id) {
  const key = revision + "/" + id;
  if (!readingKeys.has(key))
    readingKeys.set(key, decryptKey(revision, id).finally(() => readingKeys.delete(key)));
  return readingKeys.get(key);
}

async function decryptKey(revision, id) {
  if (!revisionId.test(revision) || !connectionId.test(id)) return null;
  const contents = await readOptional(join(directory, revision, keyFile(id)));
  if (!contents) return null;
  const [nonce, ...encrypted] = contents.split("\n");
  const material = await derive(await keyPassword() + "-" + nonce, "", 100000, 48, "sha256");
  const decipher = createDecipheriv("aes-256-cbc", material.subarray(0, 32), material.subarray(32));
  return Buffer.concat([decipher.update(Buffer.from(encrypted.join(""), "base64")), decipher.final()]).toString("utf8");
}

export async function checkStandConnection(id) {
  if (!connectionId.test(id)) return {issue:"connection_not_found"};
  const state = await standConnectionState();
  if (!state.enabled || state.busy) return {issue:"connection_in_progress"};
  const connection = state.items.find((item) => item.id === id && !item.pendingRemoval);
  if (!connection) return {issue:"connection_not_found"};
  const key = await readStandConnectionKey(state.desiredRevision, id);
  if (!key) return {issue:"connection_in_progress"};
  const issue = await probe(connection, key);
  return issue ? {issue} : {verified:true};
}

async function publish(revision) {
  const path = join(directory, "current");
  await writeFile(path + ".tmp", revision + "\n", {mode:0o600});
  await rename(path + ".tmp", path);
}

export async function saveStandConnection(method, id, body, owner) {
  if (!directory || !secretDirectory) return {issue:"connections_disabled"};
  if (saving) return {issue:"connection_in_progress"};
  saving = true;
  try {
    const previous = (await readOptional(join(directory, "current"))).trim() || blank;
    const applied = (await readOptional(join(directory, "applied"))).trim();
    if (applied === "external") return {issue:"connections_disabled"};
    if (!applied) return {issue:"connection_in_progress"};
    const items = await manifest(previous);
    const existing = id && items.find((item) => item.id === id);
    if (id && (!connectionId.test(id) || !existing)) return {issue:"connection_not_found"};
    if (method === "POST" && items.length >= 24) return {issue:"connection_limit"};
    const revision = randomBytes(16).toString("hex");
    let replacement;
    let apiKey;
    if (method !== "DELETE") {
      const input = inputs(body);
      if (input.issue) return input;
      if (!hasValidCheck(body.receipt, input, owner)) return {issue:"connection_check_required"};
      const newId = existing?.id ?? randomUUID();
      const readable = input.modelId.toLowerCase().replace(/[^a-z0-9.-]+/g, "-").slice(0, 65);
      apiKey = input.apiKey;
      replacement = {
        id:newId, alias:existing?.modelId === input.modelId
          ? existing.alias : "external-" + readable + "-" + newId.slice(0, 8),
        baseUrl:input.baseUrl, modelId:input.modelId, disableThinking:input.disableThinking, version:revision,
      };
    }
    const updated = method === "DELETE" ? items.filter((item) => item.id !== id)
      : method === "PUT" ? items.map((item) => item.id === id ? replacement : item) : [...items, replacement];
    const folder = join(directory, revision);
    await mkdir(folder, {mode:0o700});
    try {
      const config = {openaiConnections:{}, models:{}};
      for (const item of updated) {
        const apiKeyEnv = "PANEL_MODEL_KEY_" + item.id.replaceAll("-", "");
        config.openaiConnections[item.id] = {baseUrl:item.baseUrl, apiKeyEnv};
        config.models[item.alias] = {connection:item.id, modelId:item.modelId};
        if (item.disableThinking) config.models[item.alias].parameters = {thinking:{type:"disabled"}};
        const file = keyFile(item.id);
        if (item === replacement) await writeKey(join(folder, file), apiKey);
        else await writeFile(join(folder, file), await readFile(join(directory, previous, file)), {mode:0o600});
      }
      await writeFile(join(folder, "models.json"), JSON.stringify(config), {mode:0o600});
      await writeFile(join(folder, "manifest.json"), JSON.stringify(updated), {mode:0o600});
      await writeFile(join(folder, "parent"), previous + "\n", {mode:0o600});
      await publish(revision);
    } catch (error) {
      await rm(folder, {recursive:true, force:true});
      throw error;
    }
    return {saved:true};
  } finally {
    saving = false;
  }
}
