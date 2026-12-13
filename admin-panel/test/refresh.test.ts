import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate } from "node:timers/promises";
import { connectionRefresh } from "../public/src/refresh.ts";

test("model refresh stops after 40 retries and can start again", async t => {
  t.mock.timers.enable({apis:["setTimeout"]});
  let calls = 0;
  const refresh = connectionRefresh(async () => { calls++; throw new Error("backend_unavailable"); });
  const tick = async () => { t.mock.timers.tick(15_000); await setImmediate(); };
  await assert.rejects(refresh(), /backend_unavailable/);
  for (let i = 0; i < 41; i++) await tick();
  assert.equal(calls, 41);
  await assert.rejects(refresh(), /backend_unavailable/);
  await tick();
  assert.equal(calls, 43);
});
