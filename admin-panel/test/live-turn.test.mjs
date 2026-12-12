import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { createContext, runInContext } from "node:vm";

function panel(liveApi) {
  const ui = createContext({
    AbortSignal, AbortController, URLSearchParams, crypto, setTimeout, clearTimeout, liveApi,
    document:{querySelector:() => ({hidden:true})}, window:{addEventListener() {}},
    performance:{getEntriesByType:() => []}, setupWorkspacePicker() {},
    liveOwner:"tester", reviewStoragePrefix:"test.", preference:() => null, remember() {},
    recordStep() {}, scheduleStep() {}, panelWebSearchEnabled:() => false,
    executionEndEvents:new Set(["thread.completed", "thread.cancelled"]),
  });
  for (const script of ["scenarios", "history", "live-turn", "chat"]) {
    const source = readFileSync(new URL("../public/js/" + script + ".js", import.meta.url), "utf8");
    runInContext(source, ui, {filename:script + ".js"});
  }
  return ui;
}

function running() {
  return {manual:true, id:"run", chatId:"chat", started:Date.now(), state:"running",
    pendingTurn:{content:"Hello", clientMessageId:"request", userSettings:{}},
    liveTurns:[], events:[], messages:[]};
}

function terminal(type, payload) {
  return {items:[{type, seq:1, executionId:"thread", createdAt:new Date().toISOString(), payload}]};
}

test("Stop after a lost submit ACK recovers the same receipt and waits for terminal status", async () => {
  const run = running();
  const ids = [];
  let cancelled = false;
  let polls = 0;
  const ui = panel(async (path, method, body) => {
    if (path.endsWith("/messages")) {
      ids.push(body.clientMessageId);
      if (ids.length === 1) {
        run.stopRequested = true;
        throw new Error("chat_command_timeout");
      }
      return {execution:{id:"thread"}};
    }
    if (path.endsWith("/cancel-active")) {
      assert.equal(body.threadId, "thread");
      assert.equal(cancelled, false);
      cancelled = true;
      return {};
    }
    if (path.includes("/events?")) return polls++ ? terminal("thread.cancelled") : {items:[]};
    return {};
  });
  await ui.advanceLive(run);
  assert.equal(run.state, "running");
  await ui.advanceLive(run);
  assert.equal(run.state, "running");
  assert.ok(cancelled);
  await ui.advanceLive(run);
  assert.deepEqual(ids, ["request", "request"]);
  assert.equal(run.state, "cancelled");
  assert.equal(run.pendingTurn, undefined);
});

test("Stop before submission does not send anything", async () => {
  const run = running();
  run.stopRequested = true;
  const ui = panel(() => assert.fail("unexpected request"));
  await ui.advanceLive(run);
  assert.equal(run.state, "cancelled");
});

test("lost connection exhausts retries without reporting a successful cancellation", async () => {
  const run = running();
  run.stopRequested = run.pendingTurn.submitted = true;
  let calls = 0;
  const ui = panel(async () => { calls++; throw new Error("chat_socket_unavailable"); });
  for (let i = 0; i < 10; i++) await ui.advanceLive(run);
  assert.equal(calls, 4);
  assert.equal(run.state, "failed");
  assert.match(run.liveError, /could not be confirmed/);
});

test("a missing reply and an alive but stalled turn both have deadlines", async () => {
  for (const completed of [true, false]) {
    const run = running();
    run.pendingTurn.executionId = "thread";
    const ui = panel(async path => path.includes("/events?")
      ? completed ? terminal("thread.completed") : {items:[], threadStatus:{threadId:"thread", alive:true, status:"running"}}
      : {});
    await ui.advanceLive(run);
    assert.equal(run.state, "running");
    const field = completed ? "recoverUntil" : "deadline";
    assert.ok(run.pendingTurn[field] > Date.now());
    run.pendingTurn[field] = Date.now() - 1;
    await ui.advanceLive(run);
    assert.equal(run.state, "failed");
    assert.match(run.liveError, completed ? /restored/ : /stopped waiting/);
  }
});

test("restore replies beyond the first page by message ID", async () => {
  const run = running();
  run.pendingTurn.executionId = "thread";
  const pages = [];
  const ui = panel(async path => {
    if (path.includes("/events?")) return terminal("thread.completed");
    if (path.endsWith("/executions/thread")) return {assistantMessageId:"target"};
    pages.push(path);
    if (path.includes("afterSeq=100")) return {items:[{seq:101, id:"target", content:"Found"}]};
    return {items:Array.from({length:100}, (_, i) => ({seq:i + 1}))};
  });
  await ui.advanceLive(run);
  assert.equal(run.state, "completed");
  assert.equal(run.messages.at(-1).text, "Found");
  assert.equal(pages.length, 2);
});

test("replayed transient events are deduplicated and idle polling backs off", async () => {
  const run = running();
  run.pendingTurn.executionId = "thread";
  const clientEvents = [{type:"assistant.message", executionId:"thread", clientEventId:"one",
    createdAt:new Date().toISOString(), payload:{content:"Working"}}];
  let last;
  const ui = panel(async path => { last = path; return {items:[], clientEvents}; });
  for (let i = 0; i < 20; i++) await ui.advanceLive(run);
  assert.match(last, /afterClientEvent=one/);
  assert.equal(run.messages.length, 1);
  assert.equal(run.events.length, 1);
  assert.equal(run.pendingTurn.pollDelay, 2000);
});

test("250 turns use paged history, a cached usage record and bounded detail batches", async () => {
  let requests = 0, active = 0, peak = 0;
  const ui = panel(async path => {
    requests++;
    if (path.includes("/executions/")) {
      peak = Math.max(peak, ++active);
      await new Promise(setImmediate);
      active--;
      return {usage:{totalTokens:2}};
    }
    const url = new URL(path, "http://localhost/");
    const start = Number(url.searchParams.get("afterSeq"));
    const end = url.pathname.endsWith("/events") ? 250 : 500;
    return {items:Array.from({length:Math.min(100, end - start)}, (_, i) => ({
      seq:start + i + 1, type:"thread.completed", executionId:String(start + i + 1),
    }))};
  });
  const signal = new AbortController().signal;
  const run = running();
  const {items:events} = await ui.loadChatPages("chat", "events", signal);
  const {items:messages} = await ui.loadChatPages("chat", "messages", signal);
  assert.equal(messages.length, 500);
  ui.restoreChatExecutions(run, events, {details:[{execution:{id:"250"}, usage:{total:5}}]});
  await ui.loadExecutionDetails(run, 1, signal);
  assert.equal(requests, 10);
  assert.equal(run.pendingDetails.length, 248);
  await ui.loadExecutionDetails(run, 20, signal);
  assert.equal(requests, 30);
  assert.equal(peak, 4);
  assert.equal(run.liveTokenTotal, 47);
  assert.equal(run.pendingDetails.length, 228);
});

test("storage quota failures keep bounded fallback history and remove stale pending submissions", () => {
  const ui = panel();
  const removed = [];
  ui.sessionStorage = ui.localStorage = {
    getItem:() => null, setItem() { throw new Error("full"); }, removeItem(key) { removed.push(key); },
  };
  for (let i = 0; i < 200; i++) {
    ui.saveArchive({id:String(i)});
    ui.saveChatReference({chatId:String(i)});
  }
  assert.equal(ui.readArchive().length, 12);
  assert.equal(ui.readChatArchive([]).length, 12);
  ui.saveManualChat();
  ui.rememberActive(new Map([["run", running()]]), "run");
  assert.deepEqual(removed, ["souz.panel.tester.chat", "test.active"]);
});

test("model refresh stops retrying after repeated failures and can start again", async () => {
  let next, calls = 0;
  const context = createContext({
    liveOwner:"tester", settingsCategoryButtons:[], liveWorkspaceReady:new Promise(() => {}),
    document:{querySelector:() => ({addEventListener() {}})},
    setTimeout(callback) { next = callback; }, clearTimeout() { next = undefined; },
    async liveApi() { calls++; throw new Error("backend_unavailable"); },
  });
  runInContext(readFileSync(new URL("../public/js/stand-connections.js", import.meta.url), "utf8"), context);
  await assert.rejects(context.loadStandConnections(), /backend_unavailable/);
  for (let i = 0; i < 40; i++) {
    next();
    await new Promise(setImmediate);
  }
  assert.equal(next, undefined);
  assert.equal(calls, 41);
  await assert.rejects(context.loadStandConnections(), /backend_unavailable/);
  assert.equal(typeof next, "function");
});
