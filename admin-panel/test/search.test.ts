import assert from "node:assert/strict";
import { mkdtemp, readdir, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { deleteSearch, searchAvailable } from "../server/search-settings.ts";
import { checkSearch, configureSearch, searchWithPolza } from "../server/web-search.ts";

test("search credentials are independent, encrypted and replaced only after a successful search", async t => {
  const dir = await mkdtemp(join(tmpdir(), "panel-search-"));
  t.after(() => rm(dir, {recursive:true, force:true}));
  process.env.PANEL_SEARCH_DIR = join(dir, "profiles");
  process.env.PANEL_SEARCH_SECRET_DIR = join(dir, "secret");
  const signal = new AbortController().signal;
  const calls:{key:string|null, body:Record<string, unknown>, url:string}[] = [];
  t.mock.method(globalThis, "fetch", async (url:string, init:RequestInit) => {
    const key = new Headers(init.headers).get("Authorization");
    calls.push({key, body:JSON.parse(String(init.body)), url});
    if (key === "Bearer bad") return new Response("bad", {status:401});
    return Response.json({choices:[{message:{annotations:[{url:"https://example.test", content:"source"}]}}]});
  });
  const draft = {apiKey:"search-only-key", modelId:"search-model", disableThinking:true};
  const checked = await checkSearch("alice", draft, signal);
  assert.deepEqual(Object.keys(checked), ["receipt"]);
  assert.equal(await searchAvailable("alice"), false);
  for (const receipt of [undefined, checked.receipt.slice(0, -1)])
    await assert.rejects(configureSearch("alice", {...draft, receipt}), /connection_check_required/);
  const input = {...draft, ...checked};
  await assert.rejects(configureSearch("bob", input), /connection_check_required/);
  for (const change of [{apiKey:"other"}, {modelId:"other"}, {disableThinking:false}])
    await assert.rejects(configureSearch("alice", {...input, ...change}), /connection_check_required/);
  assert.deepEqual(await configureSearch("alice", input), {modelId:draft.modelId, disableThinking:true});
  const afterExpiry = Date.now() + 5 * 60_000;
  t.mock.method(Date, "now", () => afterExpiry);
  await assert.rejects(configureSearch("alice", input), /connection_check_required/);
  const [file] = await readdir(process.env.PANEL_SEARCH_DIR);
  assert.equal((await readFile(join(process.env.PANEL_SEARCH_DIR, file))).includes(draft.apiKey), false);
  assert.equal(await searchAvailable("bob"), false);
  assert.equal((await searchWithPolza("bob", "question", signal)).status, "failed");
  assert.equal(calls.length, 1);
  await assert.rejects(checkSearch("alice", {...draft, apiKey:"bad"}, signal), /search_check_failed/);
  const result = await searchWithPolza("alice", "question", signal);
  assert.equal(result.status, "succeeded");
  assert.ok(!JSON.stringify(result).includes(draft.apiKey));
  const {key, body, url} = calls.at(-1)!;
  assert.equal(key, "Bearer search-only-key");
  assert.equal(url, "https://polza.ai/api/v1/chat/completions");
  assert.equal(body.model, "search-model");
  assert.deepEqual(body.thinking, {type:"disabled"});
  assert.deepEqual(body.web_search_options, {search_context_size:"low"});
  assert.match(JSON.stringify(body.messages), /question/);
  await deleteSearch("alice");
  assert.equal(await searchAvailable("alice"), false);
});
