import assert from "node:assert/strict";
import test from "node:test";
import { modelUrlAllowed, panelOrigins, readJson } from "../server/http.mjs";
import { souzChats } from "../server/souz-chat.mjs";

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

class RequestError extends Error {
  constructor(status, code) { super(code); this.status = status; }
}

const tester = {id:"owner"};
const chatId = "chat";
const submit = {kind:"message.submit", requestId:"request"};
const tick = () => new Promise(setImmediate);

function mockChats(t) {
  t.mock.timers.enable({apis:["setTimeout", "Date"]});
  const sockets = [];
  const original = globalThis.WebSocket;
  t.after(() => { globalThis.WebSocket = original; });
  globalThis.WebSocket = class extends EventTarget {
    static OPEN = 1;
    readyState = 1;
    frames = [];
    constructor() {
      super();
      sockets.push(this);
      queueMicrotask(() => this.dispatchEvent(new Event("open")));
    }
    send(data) { this.frames.push(JSON.parse(data)); }
    close() { this.readyState = 3; this.dispatchEvent(new Event("close")); }
    receive(frame) {
      this.dispatchEvent(new MessageEvent("message", {data:JSON.stringify({chatId, ...frame})}));
    }
    accept() {
      this.receive({kind:"ack", status:"accepted", requestId:this.frames.at(-1).requestId, thread:{id:"t"}});
    }
    tool(toolCallId, threadId = "t") {
      this.receive({kind:"event", seq:null, threadId, type:"tool.call.started",
        payload:{toolCallId, name:"demo.trains", arguments:{operation:"schedule", date:"2026-12-10"}}});
    }
  };
  return {sockets, chats:souzChats("http://mock.invalid", async () => {}, RequestError)};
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
  const cursor = chats.events(tester, chatId).at(-1).clientEventId;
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
  assert.equal(socket.frames.at(-1).error.code, "client_tool_busy");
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
