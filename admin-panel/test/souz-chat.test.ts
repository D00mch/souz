import assert from "node:assert/strict";
import test, {after, type TestContext} from "node:test";
import {once} from "node:events";
import {mkdir, mkdtemp, rm, writeFile} from "node:fs/promises";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {setImmediate as tick} from "node:timers/promises";
import type {Command} from "../server/protocol.ts";

const directory = await mkdtemp(join(tmpdir(), "souz-chat-test-"));
after(() => rm(directory, {recursive:true, force:true}));
const connections = join(directory, "connections");
const secrets = join(directory, "secrets");
// Capture only synthetic connection paths when the server modules initialize.
const environment = {...process.env};
process.env.PANEL_CONNECTIONS_DIR = connections;
process.env.PANEL_CONNECTIONS_SECRET_DIR = secrets;
const {souzChats} = await import("../server/souz-chat.ts");
for (const name of ["PANEL_CONNECTIONS_DIR", "PANEL_CONNECTIONS_SECRET_DIR"]) {
  if (environment[name] === undefined) delete process.env[name];
  else process.env[name] = environment[name];
}
const {checkStandConnectionDraft, saveStandConnection, standConnectionState} = await import("../server/stand-connections.ts");

const tester = {id:"owner"};
const chatId = "chat";
const submit = {
  kind:"message.submit", requestId:"request", payload:{
    device:{userId:tester.id, deviceId:"panel", deviceType:"unknown", capabilities:[]},
    content:{type:"text", source:"text", text:"Hello"}, meta:{model:"demo"},
  },
} satisfies Command;

function mockChats(t:TestContext) {
  t.mock.timers.enable({apis:["setTimeout", "Date"], now:Date.parse("2026-12-10T00:00:00Z")});
  const sockets:FakeSocket[] = [];
  class FakeSocket extends EventTarget {
    readyState = 1;
    frames:{kind:string, requestId:string, afterSeq?:number, error?:{code:string},
      chatId?:string, threadId?:string, toolCallId?:string, status?:string, result?:object}[] = [];
    constructor() {
      super();
      sockets.push(this);
      queueMicrotask(() => this.dispatchEvent(new Event("open")));
    }
    send(data:string) { this.frames.push(JSON.parse(data)); this.dispatchEvent(new Event("sent")); }
    async result(toolCallId:string) {
      const find = () => this.frames.find(frame => frame.kind === "tool.result" && frame.toolCallId === toolCallId);
      while (!find()) await once(this, "sent", {signal:AbortSignal.timeout(2000)});
      return find()!;
    }
    close() { this.readyState = 3; this.dispatchEvent(new Event("close")); }
    receive(frame:object) {
      this.dispatchEvent(new MessageEvent("message", {data:JSON.stringify({chatId, createdAt:new Date().toISOString(), payload:{}, ...frame})}));
    }
    accept() {
      this.receive({kind:"ack", status:"accepted", requestId:this.frames.at(-1)!.requestId, thread:{id:"t"}});
    }
    tool(toolCallId:string, threadId = "t") {
      this.receive({kind:"event", seq:null, threadId, type:"tool.call.started",
        payload:{toolCallId, name:"demo.trains", arguments:{operation:"schedule", date:"2026-12-10"}}});
    }
  }
  const chats = souzChats("http://mock.invalid", async () => {}, () => new FakeSocket());
  t.after(() => chats.close());
  return {sockets, chats};
}

test("one socket per chat, coalesced submissions, no initial replay, reconnect from the latest cursor", async t => {
  const {sockets, chats} = mockChats(t);
  const receipts = Promise.all([chats.send(tester, chatId, submit), chats.send(tester, chatId, submit)]);
  await tick();
  const [first] = sockets;
  assert.equal(sockets.length, 1);
  assert.deepEqual(first.frames.map(f => f.kind), ["message.submit"]);
  first.accept();
  await receipts;
  await chats.resume(tester, chatId, 5, "t");
  assert.equal(first.frames.length, 1);
  first.receive({kind:"event", seq:10, threadId:"t", type:"message.created"});
  first.close();
  const reconnect = chats.resume(tester, chatId, 8, "t");
  await tick();
  const second = sockets[1];
  assert.equal(second.frames[0].kind, "chat.subscribe");
  assert.equal(second.frames[0].afterSeq, 10);
  second.accept();
  await reconnect;
  t.mock.timers.tick(300_001);
  assert.equal(second.readyState, 3);
});

test("command silence rejects the waiter and retires the socket", async t => {
  const {sockets, chats} = mockChats(t);
  const rejected = assert.rejects(chats.send(tester, chatId, submit), /chat_command_timeout/);
  await tick();
  t.mock.timers.tick(12_001);
  await rejected;
  assert.equal(sockets[0].readyState, 3);
});

test("tool ACK expiry, terminal cleanup and idle expiry release pending work", async t => {
  const {sockets, chats} = mockChats(t);
  const started = chats.send(tester, chatId, submit);
  await tick();
  const [socket] = sockets;
  socket.accept();
  await started;
  socket.tool("1");
  socket.tool("1");
  socket.tool("1", "other");
  assert.equal(socket.frames.filter(f => f.kind === "tool.result").length, 2);
  const cursor = chats.events(tester, chatId).at(-1)?.clientEventId;
  socket.receive({kind:"event", seq:3, threadId:"other", type:"thread.cancelled"});
  t.mock.timers.tick(12_001);
  socket.receive({kind:"ack", threadId:"t", toolCallId:"1", status:"accepted"});
  assert.deepEqual(chats.events(tester, chatId, cursor).map(e => e.type), ["tool.call.timed_out"]);
  for (let i = 0; i < 180; i++) {
    socket.tool(String(i));
    socket.receive({kind:"ack", threadId:"t", toolCallId:String(i), status:"accepted"});
  }
  assert.equal(chats.events(tester, chatId).length, 128);
  t.mock.timers.tick(300_001);
  assert.equal(socket.readyState, 3);
  assert.deepEqual(chats.events(tester, chatId), []);
});

test("an abandoned stream cannot keep its own socket alive", async t => {
  const {sockets, chats} = mockChats(t);
  const started = chats.send(tester, chatId, submit);
  await tick();
  const [socket] = sockets;
  socket.accept();
  await started;
  t.mock.timers.tick(250_000);
  await chats.resume(tester, chatId, 0, "t");
  t.mock.timers.tick(280_000);
  assert.equal(socket.readyState, 1);
  socket.receive({kind:"event", seq:10, threadId:"t", type:"message.created"});
  t.mock.timers.tick(20_001);
  assert.equal(socket.readyState, 3);
});

test("pending commands and tools are bounded and disconnect settles all waiters", async t => {
  const {sockets, chats} = mockChats(t);
  const waiting = Array.from({length:32}, (_, i) =>
    assert.rejects(chats.send(tester, chatId, {...submit, requestId:String(i)}), /chat_socket_unavailable/));
  await tick();
  const [socket] = sockets;
  await assert.rejects(chats.send(tester, chatId, submit), /chat_capacity/);
  for (let i = 0; i < 17; i++) socket.tool(String(i));
  assert.equal(socket.frames.at(-1)?.error?.code, "client_tool_busy");
  socket.close();
  await Promise.all(waiting);
  const failures = () => chats.events(tester, chatId).filter(e => e.type === "tool.call.failed").length;
  assert.equal(failures(), 16);
  t.mock.timers.tick(12_001);
  assert.equal(failures(), 16);
});

test("shutdown closes sockets, rejects pending work and blocks new connections", async t => {
  const {sockets, chats} = mockChats(t);
  const pending = assert.rejects(chats.send(tester, chatId, submit), /chat_socket_unavailable/);
  await tick();
  sockets[0].tool("pending");
  chats.close();
  await pending;
  assert.equal(sockets[0].readyState, 3);
  assert.deepEqual(chats.events(tester, chatId), []);
  await assert.rejects(chats.send(tester, chatId, submit), /chat_socket_unavailable/);
  assert.equal(sockets.length, 1);
});

async function configureSearch(t:TestContext) {
  await mkdir(connections, {recursive:true});
  await mkdir(secrets, {recursive:true});
  await writeFile(join(connections, "applied"), "base");
  const documents = [{url:"https://source.example.test/", title:"Fixture", text:"Synthetic search excerpt."}];
  let searches = 0;
  t.mock.method(globalThis, "fetch", async (url:string, init:RequestInit) => {
    assert.equal(url, "https://polza.ai/api/v1/chat/completions");
    assert.equal((init.headers as Record<string, string>).Authorization, "Bearer synthetic-panel-key");
    const body = JSON.parse(String(init.body));
    if (body.web_search_options) {
      searches++;
      assert.equal(body.messages.at(-1).content, "Synthetic query");
    }
    return Response.json({choices:[{message:{annotations:[{
      url:documents[0].url, title:documents[0].title, content:documents[0].text,
    }]}}]});
  });
  const draft = {baseUrl:"https://polza.ai/api/v1", modelId:"fixture", apiKey:"synthetic-panel-key", disableThinking:false};
  const checked = await checkStandConnectionDraft(draft, tester.id, new AbortController().signal);
  assert.ok("receipt" in checked && checked.receipt);
  assert.deepEqual(await saveStandConnection("POST", undefined, {...draft, receipt:checked.receipt}, tester.id), {saved:true});
  const state = await standConnectionState();
  await writeFile(join(connections, "applied"), state.desiredRevision!);
  return {documents, searches:() => searches};
}

test("opted-in search serves cross-channel correlation IDs during and after a local turn", async t => {
  const {sockets, chats} = mockChats(t);
  const {documents, searches} = await configureSearch(t);
  const pending = chats.send(tester, chatId, submit, true);
  await tick();
  let [socket] = sockets;
  socket.accept();
  await pending;
  const invoke = async (toolCallId:string, name:string, threadId:string) => {
    socket.receive({kind:"event", seq:null, threadId, type:"tool.call.started",
      payload:{toolCallId, name, arguments:{query:"Synthetic query"}}});
    const result = await socket.result(toolCallId);
    assert.equal(result.chatId, chatId);
    assert.equal(result.threadId, threadId);
    socket.receive({kind:"ack", status:"accepted", threadId, toolCallId});
    return result;
  };
  const discovery = await invoke("discover", "orion.tools.list", "cross-channel-discovery");
  assert.equal(discovery.status, "succeeded");
  assert.deepEqual(discovery.result, {tools:[(await import("../server/web-search.ts")).webSearchTool]});
  for (const [id, threadId] of [["local", "t"], ["cross", "cross-channel-1"], ["after", "cross-channel-2"]]) {
    if (id === "after") socket.receive({kind:"event", seq:1, threadId:"t", type:"thread.completed"});
    const result = await invoke(id, "web.search", threadId);
    assert.equal(result.status, "succeeded");
    assert.deepEqual(result.result, {documents});
  }
  socket.close();
  const resumed = chats.resume(tester, chatId, 1, "t", true);
  await tick();
  socket = sockets[1];
  socket.accept();
  await resumed;
  assert.equal((await invoke("reconnected", "web.search", "cross-channel-reconnected")).status, "succeeded");
  assert.equal(searches(), 4);
  await chats.resume(tester, chatId, 1, "t", false);
  assert.equal((await invoke("disabled", "web.search", "cross-channel-3")).error?.code, "client_tool_unavailable");
  assert.deepEqual((await invoke("disabled-discovery", "orion.tools.list", "cross-channel-4")).result, {tools:[]});
  assert.equal(searches(), 4);
});

test("search stays disabled by default and a rejected submission cannot authorize it", async t => {
  const {sockets, chats} = mockChats(t);
  t.mock.method(globalThis, "fetch", () => assert.fail("Disabled search must not contact a provider."));
  const pending = chats.send(tester, chatId, submit);
  await tick();
  const [socket] = sockets;
  socket.accept();
  await pending;
  const invoke = async (id:string) => {
    socket.receive({kind:"event", seq:null, threadId:"cross-channel", type:"tool.call.started",
      payload:{toolCallId:id, name:"web.search", arguments:{query:"Synthetic query"}}});
    assert.equal((await socket.result(id)).error?.code, "client_tool_unavailable");
    socket.receive({kind:"ack", status:"accepted", threadId:"cross-channel", toolCallId:id});
  };
  await invoke("default");
  const rejected = assert.rejects(chats.send(tester, chatId, {...submit, requestId:"rejected"}, true), /rejected/);
  await tick();
  socket.receive({kind:"ack", status:"rejected", requestId:"rejected"});
  await rejected;
  await invoke("after-rejection");
});

test("Disconnect revokes every owner channel despite stale polls, late ACKs and reconnects", async t => {
  const {sockets, chats} = mockChats(t);
  await configureSearch(t);
  t.mock.method(globalThis, "fetch", () => assert.fail("Revoked search must not contact a provider."));
  const owners = [tester, tester, {id:"another-owner"}];
  for (const [index, owner] of owners.entries()) {
    const pending = chats.send(owner, chatId + index, submit, true);
    await tick();
    // Leave one submit ACK in flight when Disconnect is applied.
    if (index !== 1) sockets[index].receive({kind:"ack", chatId:chatId + index,
      status:"accepted", requestId:submit.requestId, thread:{id:"t"}});
    else {
      chats.setWebSearchEnabled(tester, false);
      const retry = chats.send(owner, chatId + index, submit, false);
      await tick();
      assert.equal(sockets[index].frames.length, 1);
      sockets[index].receive({kind:"ack", chatId:chatId + index,
        status:"accepted", requestId:submit.requestId, thread:{id:"t"}});
      await retry;
    }
    await pending;
  }
  sockets[0].receive({kind:"event", chatId:chatId + 0, seq:1, threadId:"t", type:"thread.completed"});
  const staleSubmit = chats.send(tester, chatId + 0, {...submit, requestId:"stale-submit"}, true);
  await tick();
  sockets[0].receive({kind:"ack", chatId:chatId + 0, status:"accepted", requestId:"stale-submit", thread:{id:"later"}});
  await staleSubmit;
  for (const [index, socket] of sockets.entries()) {
    if (index < 2) await chats.resume(tester, chatId + index, 1, "t", true);
    const invoke = async (id:string, name:string) => {
      socket.receive({kind:"event", chatId:chatId + index, seq:null, threadId:"cross-channel",
        type:"tool.call.started", payload:{toolCallId:id, name, arguments:{query:"Synthetic query"}}});
      return socket.result(id);
    };
    assert.deepEqual((await invoke("discover", "orion.tools.list")).result,
      {tools:index < 2 ? [] : [(await import("../server/web-search.ts")).webSearchTool]});
    if (index < 2) assert.equal((await invoke("search", "web.search")).error?.code, "client_tool_unavailable");
  }
  sockets[0].close();
  const resumed = chats.resume(tester, chatId + 0, 1, "t", true);
  await tick();
  const reconnected = sockets.at(-1)!;
  reconnected.receive({kind:"ack", chatId:chatId + 0, status:"accepted", requestId:reconnected.frames[0].requestId});
  await resumed;
  reconnected.receive({kind:"event", chatId:chatId + 0, seq:null, threadId:"cross-channel",
    type:"tool.call.started", payload:{toolCallId:"reconnected", name:"web.search", arguments:{query:"Synthetic query"}}});
  assert.equal((await reconnected.result("reconnected")).error?.code, "client_tool_unavailable");
  // Only an explicit Connect can allow a later opt-in.
  chats.setWebSearchEnabled(tester, true);
  await chats.resume(tester, chatId + 0, 1, "t", true);
  reconnected.receive({kind:"event", chatId:chatId + 0, seq:null, threadId:"cross-channel",
    type:"tool.call.started", payload:{toolCallId:"enabled", name:"orion.tools.list"}});
  assert.deepEqual((await reconnected.result("enabled")).result,
    {tools:[(await import("../server/web-search.ts")).webSearchTool]});
});

for (const stage of ["preparing", "fetching"] as const) {
  test("Disconnect aborts search while " + stage + " without starting another provider request", async t => {
    const {sockets, chats} = mockChats(t);
    await configureSearch(t);
    const started = chats.send(tester, chatId, submit, true);
    await tick();
    const [socket] = sockets;
    socket.accept();
    await started;
    const fetching = Promise.withResolvers<AbortSignal>();
    let requests = 0;
    t.mock.method(globalThis, "fetch", (_url:string, {signal}:RequestInit) => {
      requests++;
      fetching.resolve(signal!);
      return new Promise<Response>((_, reject) => signal!.addEventListener("abort", () => reject(signal!.reason), {once:true}));
    });
    socket.receive({kind:"event", seq:null, threadId:"cross-channel", type:"tool.call.started",
      payload:{toolCallId:"search", name:"web.search", arguments:{query:"Synthetic query"}}});
    const signal = stage === "fetching" ? await fetching.promise : undefined;
    chats.setWebSearchEnabled(tester, false);
    assert.equal((await socket.result("search")).status, "failed");
    assert.equal(requests, stage === "fetching" ? 1 : 0);
    if (signal) assert.equal(signal.aborted, true);
    socket.receive({kind:"event", seq:null, threadId:"another-channel", type:"tool.call.started",
      payload:{toolCallId:"later", name:"web.search", arguments:{query:"Synthetic query"}}});
    assert.equal((await socket.result("later")).error?.code, "client_tool_unavailable");
    assert.equal(requests, stage === "fetching" ? 1 : 0);
  });
}
