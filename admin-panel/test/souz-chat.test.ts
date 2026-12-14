import assert from "node:assert/strict";
import test, {type TestContext} from "node:test";
import {setImmediate as tick} from "node:timers/promises";
import type {Command} from "../server/protocol.ts";
import {souzChats} from "../server/souz-chat.ts";

const tester = {id:"owner"};
const chatId = "chat";
const submit = {
  kind:"message.submit", requestId:"request", payload:{
    device:{userId:tester.id, deviceId:"panel", deviceType:"unknown", capabilities:[]},
    content:{type:"text", source:"text", text:"Hello"}, meta:{model:"demo"},
  },
} satisfies Command;

function mockChats(t:TestContext) {
  t.mock.timers.enable({apis:["setTimeout", "Date"]});
  const sockets:FakeSocket[] = [];
  class FakeSocket extends EventTarget {
    readyState = 1;
    frames:{kind:string, requestId:string, afterSeq?:number, error?:{code:string}}[] = [];
    constructor() {
      super();
      sockets.push(this);
      queueMicrotask(() => this.dispatchEvent(new Event("open")));
    }
    send(data:string) { this.frames.push(JSON.parse(data)); }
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
