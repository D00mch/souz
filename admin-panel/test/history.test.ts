import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate } from "node:timers/promises";
import { panelApi } from "../public/src/api.ts";
import { chatPages } from "../public/src/pages.ts";
import { loadExecutionDetails, restoreChatExecutions } from "../public/src/executions.ts";
import { advanceLive, queueLiveMessage } from "../public/src/live-turn.ts";
import { panelStorage } from "../public/src/storage.ts";
import { completeTokenTotal, type ScenarioRun } from "../public/src/runs.ts";

import { createdAt, message, running } from "./fixtures.ts";

test("250 turns use paged history, a cached usage record and bounded detail batches", async () => {
  let requests = 0, active = 0, peak = 0;
  const api = panelApi(async path => {
    requests++;
    if (path.includes("/executions/")) {
      peak = Math.max(peak, ++active);
      await setImmediate();
      active--;
      return {usage:{totalTokens:2}};
    }
    const url = new URL(path, "http://localhost/");
    const start = Number(url.searchParams.get("afterSeq"));
    const events = url.pathname.endsWith("/events");
    return {items:Array.from({length:Math.min(100, (events ? 250 : 500) - start)}, (_, i) => {
      const seq = start + i + 1;
      return events ? {seq, type:"thread.completed", executionId:String(seq), createdAt, payload:{}} : message(seq);
    })};
  });
  const signal = new AbortController().signal;
  const run = running();
  const {events, stored} = await chatPages(api, "chat", signal);
  assert.equal(stored.length, 500);
  restoreChatExecutions(run, events, [{execution:{id:"250",status:"completed"}, usage:{turn:250,total:5}}]);
  await loadExecutionDetails(api, run, 1, signal);
  assert.equal(requests, 10);
  assert.equal(run.pendingDetails?.length, 248);
  await loadExecutionDetails(api, run, 20, signal);
  assert.equal(requests, 30);
  assert.equal(peak, 4);
  assert.equal(run.liveTurns.reduce((sum, usage) => sum + usage.total, 0), 47);
  assert.equal(completeTokenTotal(run), undefined);
  assert.equal(run.pendingDetails?.length, 228);
});

test("quota failures bound both archives and remove stale pending submissions", () => {
  const removed:string[] = [];
  const store = panelStorage("tester", () => ({
    getItem:()=>null, setItem() { throw new Error("full"); }, removeItem(key) { removed.push(key); },
  }), () => {});
  const scenario:ScenarioRun = {...running(), manual:false, key:"demo-trains-success", autoReply:true};
  for (let i = 0; i < 200; i++) {
    store.saveArchive({...scenario, id:crypto.randomUUID()});
    store.saveChatReference(running());
  }
  const {archive,chats} = store.readHistory();
  assert.equal(archive.length, 12);
  assert.equal(chats.length, 12);
  store.saveManual(running(), "");
  store.rememberActive(new Map([[scenario.key,scenario]]), scenario.key);
  assert.deepEqual(removed, ["souz.panel.tester.chat", "souz.review.v1.live-tester.active"]);
});

function memoryStorage() {
  const values = new Map<string,string>();
  const store = panelStorage("tester", () => ({
    getItem:key => values.get(key) ?? null, setItem:(key, value) => values.set(key, value), removeItem:key => values.delete(key),
  }), () => {});
  return {store, values};
}

test("cleared chats return to history on a new message, not on reload or a delayed reply", async () => {
  const {store, values} = memoryStorage();
  const run = running();
  const id = run.chatId!;
  run.started = 1000;
  queueLiveMessage(run, "First");
  run.pendingTurn!.submitted = true;
  run.pendingTurn!.executionId = crypto.randomUUID();
  store.saveChatReference(run);
  store.saveManual(run, run.model);
  for (const key of values.keys()) if (store.storedHistoryKey(key)) values.delete(key);
  values.set(store.historyClearedKey, "2000");
  const restored = store.restoreManual(true)!.run!;
  assert.equal(store.saveChatReference(restored), false);

  const api = panelApi(async path => {
    if (path === "chats/" + id + "/messages") return {execution:{id:crypto.randomUUID()}};
    if (path.startsWith("chats/" + id + "/events?")) return {items:[{type:"thread.completed",
      executionId:restored.pendingTurn!.executionId, createdAt, payload:{response:"Reply"}}]};
    return {};
  });
  const step = () => advanceLive(restored, {api, recordStep() {}, scheduleStep() {}, archiveChat:store.saveChatReference,
    panelWebSearchEnabled:()=>false, runName:()=>"Chat"});
  await step();
  assert.equal(restored.state, "completed");
  assert.equal(store.findArchivedChat(id), undefined);
  queueLiveMessage(restored, "Continue");
  await step();
  assert.equal(restored.state, "completed");
  assert.equal(store.findArchivedChat(id)?.id, id);
  assert.equal(store.saveChatReference(restored), false);
});

test("reload restores the chat and separate draft but rejects a foreign owner and a malformed pending turn", () => {
  const run = running();
  const {store, values} = memoryStorage();
  store.saveManual(run, "demo");
  store.saveDraft("unfinished");
  const restored = store.restoreManual(true);
  assert.equal(restored?.run?.pendingTurn?.clientMessageId, run.pendingTurn!.clientMessageId);
  assert.equal(restored?.requestedModel, "demo");
  assert.equal(restored?.draft, "unfinished");
  for (const change of [{owner:"other"}, {pendingTurn:{content:"stale"}}]) {
    values.set("souz.panel.tester.chat", JSON.stringify({run:{...run, ...change}, requestedModel:"demo"}));
    assert.equal(store.restoreManual(true)?.run, undefined);
  }
});
