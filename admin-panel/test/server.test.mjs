import assert from "node:assert/strict";
import test from "node:test";
import { modelUrlAllowed, panelOrigins, readJson } from "../server/http.mjs";

test("local panel HTTP stays available alongside one explicitly configured HTTPS origin", () => {
  const origins = panelOrigins(18116, "https://panel.example.test/");
  assert.equal(origins.get("127.0.0.1:18116"), "http://127.0.0.1:18116");
  assert.equal(origins.get("localhost:18116"), "http://localhost:18116");
  assert.equal(origins.get("panel.example.test"), "https://panel.example.test");
  assert.throws(() => panelOrigins(18116, "http://panel.example.test"));
  assert.throws(() => panelOrigins(18116, "https://panel.example.test/other"));
});

test("remote HTTP model exceptions match the complete base URL", () => {
  const allow = "http://model:8080/v1/, http://other/api";
  for (const url of ["https://model/v1", "http://localhost:9000", "http://[::1]", "http://127.0.0.1",
    "http://model:8080/v1", "http://other/api/"]) assert.ok(modelUrlAllowed(new URL(url), allow));
  for (const url of ["http://model:8081/v1", "http://other/api2", "http://model:8080", "http://outside.test"])
    assert.equal(modelUrlAllowed(new URL(url), allow), false);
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
