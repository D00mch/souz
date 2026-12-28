import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate } from "node:timers/promises";
import { panelApi } from "../public/src/api.ts";
import { advanceLive } from "../public/src/live-turn.ts";
import { completeTokenTotal, type Run, type ScenarioRun } from "../public/src/runs.ts";
import { proposedTurn, scriptedReply } from "../public/src/scenarios.ts";

import { createdAt, message, running } from "./fixtures.ts";

function advance(request:Parameters<typeof panelApi>[0]) {
  const api = panelApi(request);
  return (run:Run) => advanceLive(run, {api, recordStep() {}, scheduleStep() {}, archiveChat() {},
    panelWebSearchEnabled:()=>false, runName:()=>"Chat"});
}

function terminal(type:string) {
  return {items:[{type, seq:1, executionId:"thread", createdAt, payload:{}}]};
}

test("scenario retries usage reads without resubmitting turns or reporting a partial total", async t => {
  t.mock.timers.enable({apis:["setTimeout"]});
  const run:ScenarioRun = {...running(), manual:false, key:"demo-trains-success", autoReply:true};
  const reads = [0, 0, 0];
  let submitted = 0;
  const step = advance(async path => {
    if (path.endsWith("/messages")) return {execution:{id:String(++submitted)}};
    if (path.includes("/events?")) return {items:[{type:"thread.completed", seq:submitted,
      executionId:String(submitted), createdAt, payload:{response:"OK"}}]};
    const attempt = ++reads[submitted - 1];
    if (submitted === 2 || (submitted === 1 && attempt < 3)) throw new TypeError("Failed to fetch");
    return {usage:{totalTokens:1000}};
  });
  for (const total of [1000, undefined, undefined]) {
    const turn = step(run);
    await setImmediate();
    for (const ms of [500, 1000]) {
      t.mock.timers.tick(ms);
      await setImmediate();
    }
    await turn;
    assert.equal(completeTokenTotal(run), total);
  }
  assert.equal(submitted, 3);
  assert.deepEqual(reads, [3, 3, 1]);
  assert.equal(run.state, "completed");
  assert.deepEqual(run.liveTurns.map(usage => usage.turn), [1, 3]);
});

test("scenario replay uses recorded answers, then respects manual mode and the three-turn limit", () => {
  const run:ScenarioRun = {...running(), manual:false, key:"demo-trains-success", state:"waiting",
    pendingTurn:undefined, autoReply:false, recordedReplies:["My own reply"],
    executions:[{id:"one", status:"completed"}]};
  assert.equal(scriptedReply(run), "My own reply");
  run.executions!.push({id:"two", status:"completed"});
  assert.equal(scriptedReply(run), undefined);
  assert.ok(proposedTurn(run));
  run.autoReply = true;
  assert.equal(scriptedReply(run), proposedTurn(run));
  run.key = "demo-trains-error";
  assert.match(scriptedReply(run)!, /availability/);
  run.executions!.push({id:"three", status:"completed"});
  assert.equal(scriptedReply(run), undefined);
});

test("Stop retries the lost submit ACK with the same ID and waits for confirmed cancellation", async () => {
  const run = running();
  const requestId = run.pendingTurn!.clientMessageId;
  const ids:unknown[] = [];
  let cancels = 0, polls = 0;
  const step = advance(async (path, _, body) => {
    if (path.endsWith("/messages")) {
      ids.push(body && "clientMessageId" in body && body.clientMessageId);
      if (ids.length === 1) {
        run.stopRequested = true;
        throw new Error("chat_command_timeout");
      }
      return {execution:{id:"thread"}};
    }
    if (path.endsWith("/cancel-active")) {
      assert.equal(body && "threadId" in body && body.threadId, "thread");
      cancels++;
    }
    if (path.includes("/events?")) return polls++ ? terminal("thread.cancelled") : {items:[]};
    return {};
  });
  await step(run);
  assert.equal(run.state, "running");
  await step(run);
  assert.equal(run.state, "running");
  assert.equal(cancels, 1);
  await step(run);
  assert.deepEqual(ids, [requestId, requestId]);
  assert.equal(cancels, 1);
  assert.equal(run.state, "cancelled");
  assert.equal(run.pendingTurn, undefined);
});

test("Stop before submission sends nothing", async () => {
  const run = running();
  run.stopRequested = true;
  await advance(() => assert.fail("unexpected request"))(run);
  assert.equal(run.state, "cancelled");
});

test("a disconnected cancellation exhausts three retries without confirming Stop", async () => {
  const run = running();
  run.stopRequested = run.pendingTurn!.submitted = true;
  let calls = 0;
  const step = advance(async () => { calls++; throw new Error("chat_socket_unavailable"); });
  for (let i = 0; i < 10; i++) await step(run);
  assert.equal(calls, 4);
  assert.equal(run.state, "failed");
  assert.match(run.liveError!, /could not be confirmed/);
});

for (const [label, field, expected] of [
  ["missing reply", "recoverUntil", /restored/], ["alive but stalled turn", "deadline", /stopped waiting/],
] as const) {
  test(label + " has a deadline", async () => {
    const run = running();
    const turn = run.pendingTurn!;
    turn.executionId = "thread";
    const step = advance(async path => !path.includes("/events?") ? {} : field === "recoverUntil"
      ? terminal("thread.completed") : {items:[], threadStatus:{threadId:"thread", alive:true, status:"running"}});
    await step(run);
    assert.equal(run.state, "running");
    assert.ok(turn[field]! > Date.now());
    turn[field] = Date.now() - 1;
    await step(run);
    assert.equal(run.state, "failed");
    assert.match(run.liveError!, expected);
  });
}

test("restore replies beyond the first page by message ID", async () => {
  const run = running();
  run.pendingTurn!.executionId = "thread";
  let pages = 0;
  await advance(async path => {
    if (path.includes("/events?")) return terminal("thread.completed");
    if (path.endsWith("/executions/thread")) return {assistantMessageId:"101"};
    pages++;
    return {items:path.includes("afterSeq=100") ? [message(101), message(102)] : Array.from({length:100}, (_, i) => message(i+1))};
  })(run);
  assert.equal(run.state, "completed");
  assert.equal(run.messages.at(-1)?.text, "Reply 101");
  assert.equal(pages, 2);
});

test("replayed transient events are deduplicated and idle polling backs off", async () => {
  const run = running();
  run.pendingTurn!.executionId = "thread";
  const clientEvents = [{type:"assistant.message", executionId:"thread", clientEventId:"one",
    createdAt, payload:{content:"Working"}}];
  let last = "";
  const step = advance(async path => { last = path; return {items:[], clientEvents}; });
  for (let i = 0; i < 20; i++) await step(run);
  assert.match(last, /afterClientEvent=one/);
  assert.equal(run.messages.length, 1);
  assert.equal(run.events.length, 1);
  assert.equal(run.pendingTurn!.pollDelay, 2000);
});

test("Disconnect removes a running turn's latched search preference from subsequent polls", async () => {
  const run = running();
  let enabled = true;
  const polls:string[] = [];
  const api = panelApi(async path => {
    if (path.endsWith("/messages")) return {execution:{id:"thread"}};
    polls.push(path);
    return {items:[]};
  });
  const step = () => advanceLive(run, {api, recordStep() {}, scheduleStep() {}, archiveChat() {},
    panelWebSearchEnabled:() => enabled, runName:() => "Chat"});
  await step();
  assert.match(polls[0], /webSearch=true/);
  enabled = false;
  run.pendingTurn!.nextStatusCheck = 0;
  await step();
  assert.doesNotMatch(polls[1], /webSearch=true/);
  assert.equal(run.pendingTurn!.webSearch, false);
});

for (const optedIn of [true, false]) {
  test(`restored search opt-in ${optedIn} survives polling before bootstrap completes`, async () => {
    const run = running();
    run.webSearch = run.pendingTurn!.webSearch = optedIn;
    run.pendingTurn!.submitted = true;
    run.pendingTurn!.executionId = "thread";
    let enabled:boolean|undefined;
    const polls:URLSearchParams[] = [];
    const api = panelApi(async path => {
      assert.match(path, /\/events\?/); // Recovery polls the accepted turn without resubmitting it.
      polls.push(new URL(path, "http://localhost/").searchParams);
      return {items:[], threadStatus:{threadId:"thread", alive:true, status:"running"}};
    });
    const step = () => advanceLive(run, {api, recordStep() {}, scheduleStep() {}, archiveChat() {},
      panelWebSearchEnabled:() => enabled, runName:() => "Chat"});
    // Two status polls happen while the bootstrap request is still in flight.
    for (const available of [undefined, undefined, true, false, true]) {
      enabled = available;
      run.pendingTurn!.nextStatusCheck = 0;
      await step();
      const expected = optedIn && polls.length <= 3;
      assert.equal(polls.at(-1)!.get("webSearch"), expected ? "true" : null);
      assert.equal(run.pendingTurn!.webSearch, expected);
      assert.equal(run.state, "running");
    }
    assert.equal(polls.length, 5);
  });
}
