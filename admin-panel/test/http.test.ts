import assert from "node:assert/strict";
import test from "node:test";
import { panelOrigins, readJson } from "../server/http.ts";

test("local panel HTTP stays available alongside one explicitly configured HTTPS origin", () => {
  const origins = panelOrigins(18116, "https://panel.example.test/");
  assert.equal(origins.get("127.0.0.1:18116"), "http://127.0.0.1:18116");
  assert.equal(origins.get("localhost:18116"), "http://localhost:18116");
  assert.equal(origins.get("panel.example.test"), "https://panel.example.test");
  assert.throws(() => panelOrigins(18116, "http://panel.example.test"));
  assert.throws(() => panelOrigins(18116, "https://panel.example.test/other"));
});

test("oversized chunked upstream bodies are cancelled while reading", async () => {
  let cancelled = false;
  const body = new ReadableStream({
    pull(controller) { controller.enqueue(new Uint8Array(32)); },
    cancel() { cancelled = true; },
  });
  await assert.rejects(readJson(new Response(body), 63), /response_too_large/);
  assert.ok(cancelled);
  assert.equal(body.locked, false);
  assert.deepEqual(await readJson(new Response('{"ok":true}'), 11), {ok:true});
});
