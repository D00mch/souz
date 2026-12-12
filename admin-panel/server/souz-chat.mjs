import { randomUUID } from "node:crypto";
import { polzaSearchAvailable, searchWithPolza, webSearchTool } from "./web-search.mjs";
import { demoTrainTool, runDemoTrainTool } from "./demo-trains.mjs";

const clientType = "backend";
const timeoutMs = 12_000;
const idleMs = 300_000;
const maxChats = 128;
const maxTools = 16;
const maxCommands = 32;

export function souzChats(backend, verifyOwner, RequestError) {
  const chats = new Map();
  let closing = false;
  const endpoint = backend.replace(/^http/, "ws") + "/v1/ws?clientType=" + clientType;
  const keyFor = (tester, chatId) => JSON.stringify([tester.id, chatId]);

  async function open(tester, chatId, threadId, webSearchEnabled) {
    if (closing) throw new RequestError(503, "chat_socket_unavailable");
    const key = keyFor(tester, chatId);
    let chat = chats.get(key);
    if (!chat) {
      if (chats.size >= maxChats) throw new RequestError(503, "chat_capacity");
      chat = {events:[], cursor:0};
      chats.set(key, chat);
    }
    const setWebSearch = (id, allowed) => {
      if (!id || allowed === undefined) return;
      chat.searchThread = allowed ? id : undefined;
    };
    setWebSearch(threadId, webSearchEnabled);
    if (chat.ready) return chat.ready;
    const pending = new Map();
    const toolResults = new Map();
    let socket;
    let subscribed = false;
    let subscribing;
    let disconnected = false;
    const unavailable = () => new RequestError(502, "chat_socket_unavailable");
    const record = (event) => {
      chat.events.push({...event, clientEventId:randomUUID()});
      if (chat.events.length > 128) chat.events.shift();
    };
    const recordToolResult = (call, result, error) => {
      const status = error ? "failed" : result.status;
      record({type:status === "succeeded" ? "tool.call.finished" : status === "timed_out"
        ? "tool.call.timed_out" : "tool.call.failed", executionId:call.threadId, createdAt:new Date().toISOString(),
        payload:{...call.summary, status, durationMs:Math.round(performance.now() - call.started),
          resultPreview:error ? {error} : result.result ?? result}});
    };
    const releaseTool = (key) => {
      const call = toolResults.get(key);
      if (call) {
        clearTimeout(call.timer);
        call.controller.abort();
        toolResults.delete(key);
      }
      return call;
    };
    const refresh = () => {
      clearTimeout(chat.timeout);
      chat.timeout = setTimeout(() => {
        if (chats.get(key) === chat) chats.delete(key);
        socket?.close();
      }, idleMs).unref();
    };
    const ready = async () => {
      await verifyOwner(tester, chatId);
      if (closing) throw unavailable();
      socket = new WebSocket(endpoint);
      const disconnect = () => {
        if (disconnected) return;
        disconnected = true;
        if (chat.ready === connection) {
          chat.ready = undefined;
          chat.retire = undefined;
        }
        for (const {reject} of pending.values()) reject(unavailable());
        for (const id of toolResults.keys())
          recordToolResult(releaseTool(id), null, {code:"chat_socket_unavailable"});
      };
      const retire = () => {
        disconnect();
        socket.close();
      };
      chat.retire = retire;
      socket.addEventListener("close", disconnect, {once:true});
      socket.addEventListener("error", disconnect, {once:true});
      const opened = new Promise((resolve, reject) => {
        const timeout = setTimeout(() => {
          socket.close();
          reject(new RequestError(504, "chat_socket_timeout"));
        }, timeoutMs);
        socket.addEventListener("open", () => { clearTimeout(timeout); resolve(); }, {once:true});
        const failed = () => { clearTimeout(timeout); reject(unavailable()); };
        socket.addEventListener("error", failed, {once:true});
        socket.addEventListener("close", failed, {once:true});
      });

      socket.addEventListener("message", async ({data}) => {
        let frame;
        try { frame = JSON.parse(data); }
        catch { socket.close(); return; }
        if (disconnected || frame?.chatId !== chatId) return;
        if (frame.kind === "ack") {
          if (frame.toolCallId) {
            const call = releaseTool(frame.threadId + "/" + frame.toolCallId);
            if (call?.result && !frame.duplicate) recordToolResult(call, call.result,
              frame.status === "accepted" ? undefined : frame.error ?? {code:"chat_command_rejected"});
            return;
          }
          const request = pending.get(frame.requestId);
          if (request) {
            if (frame.status === "accepted") {
              if (request.kind === "message.submit" || request.kind === "chat.subscribe") subscribed = true;
              setWebSearch(frame.thread?.id, request.webSearch);
              request.resolve(frame);
            }
            else request.reject(new RequestError(409, frame.error?.code || "chat_command_rejected", frame.error?.message));
          }
          return;
        }
        if (frame.kind === "status" && frame.type === "thread.status") {
          const {status, alive, acceptsInput, error} = frame;
          record({type:frame.type, executionId:frame.threadId, createdAt:frame.observedAt,
            payload:{status, alive, acceptsInput, error}});
          return;
        }
        if (frame.kind !== "event") return;
        // Only browser activity renews the lease, even if an abandoned thread keeps streaming.
        if (frame.seq !== null) {
          if (Number.isSafeInteger(frame.seq)) chat.cursor = Math.max(chat.cursor, frame.seq);
          if (["thread.completed", "thread.failed", "thread.cancelled"].includes(frame.type)) {
            if (chat.searchThread === frame.threadId) delete chat.searchThread;
            for (const [id, call] of toolResults)
              if (call.threadId === frame.threadId) releaseTool(id);
          }
          return;
        }
        if (frame.type === "assistant.message" && typeof frame.payload?.content === "string" && frame.payload.content.trim()) {
          record({type:frame.type, executionId:frame.threadId, createdAt:frame.createdAt,
            payload:{content:frame.payload.content}});
          return;
        }
        if (frame.type !== "tool.call.started" || !frame.threadId || !frame.payload?.toolCallId) return;
        const {toolCallId, name, arguments:args} = frame.payload;
        const id = frame.threadId + "/" + toolCallId;
        if (toolResults.has(id)) return;
        const remaining = Date.parse(frame.payload.deadlineAt) - Date.now();
        const budget = Number.isFinite(remaining) ? Math.min(remaining, 60_000) : 60_000;
        if (budget <= 0) return;
        if (toolResults.size >= maxTools) {
          try {
            socket.send(JSON.stringify({kind:"tool.result", chatId, threadId:frame.threadId, toolCallId,
              status:"failed", error:{code:"client_tool_busy", message:"Too many pending client tools."}}));
          } catch { retire(); }
          return;
        }
        const summary = name === demoTrainTool.name ? {toolCallId, name, simulated:true, arguments:args} : {toolCallId, name};
        const call = {summary, threadId:frame.threadId, started:performance.now(), controller:new AbortController()};
        const expire = () => {
          if (releaseTool(id)) recordToolResult(call, {status:"timed_out", error:{code:"client_tool_timeout"}});
        };
        call.timer = setTimeout(expire, budget);
        toolResults.set(id, call);
        record({type:frame.type, executionId:frame.threadId, createdAt:frame.createdAt,
          payload:{...summary, query:name === webSearchTool.name ? args?.query : undefined, deadlineAt:frame.payload.deadlineAt}});
        let result;
        const webSearchAllowed = chat.searchThread === frame.threadId;
        if (name === webSearchTool.name && webSearchAllowed) result = await searchWithPolza(args?.query, call.controller.signal);
        else if (name === demoTrainTool.name) result = runDemoTrainTool(args);
        else if (name === "orion.tools.list") {
          const tools = webSearchAllowed && await polzaSearchAvailable() ? [webSearchTool] : [];
          result = {status:"succeeded", result:{tools}};
        }
        else result = {status:"failed", error:{code:"client_tool_unavailable", message:"This panel does not supply the requested device tool."}};
        if (toolResults.get(id) !== call) return;
        clearTimeout(call.timer);
        const ackBudget = Math.min(timeoutMs, budget - (performance.now() - call.started));
        if (ackBudget <= 0) return expire();
        call.timer = setTimeout(expire, ackBudget);
        call.result = result;
        try {
          socket.send(JSON.stringify({kind:"tool.result", chatId, threadId:frame.threadId, toolCallId, ...result}));
        } catch {
          retire();
        }
      });
      await opened;
      const send = async (frame, webSearch) => {
        if (disconnected || socket.readyState !== WebSocket.OPEN) throw unavailable();
        refresh();
        const text = JSON.stringify({...frame, chatId});
        let request = pending.get(frame.requestId);
        if (request) {
          if (request.text !== text || request.webSearch !== webSearch) throw new RequestError(409, "chat_request_conflict");
          return request.result;
        }
        if (pending.size >= maxCommands) throw new RequestError(503, "chat_capacity");
        let timeout;
        const result = new Promise((resolve, reject) => {
          request = {resolve, reject};
          timeout = setTimeout(() => {
            reject(new RequestError(504, "chat_command_timeout"));
            retire();
          }, timeoutMs);
        }).finally(() => {
          clearTimeout(timeout);
          pending.delete(frame.requestId);
        });
        pending.set(frame.requestId, {...request, result, text, webSearch, kind:frame.kind});
        try { socket.send(text); }
        catch { retire(); }
        return result;
      };
      // Souz subscribes accepted submissions to live events. Only reconnects need replay.
      return {
        send,
        resume(afterSeq) {
          refresh();
          if (subscribed) return;
          subscribing ??= send({kind:"chat.subscribe", requestId:randomUUID(),
            afterSeq:Math.max(chat.cursor, afterSeq)}).catch((error) => {
            retire();
            throw error;
          });
          return subscribing;
        },
      };
    };
    refresh();
    const connection = ready();
    chat.ready = connection;
    try { return await connection; }
    catch (error) {
      if (chat.ready === connection) chat.ready = undefined;
      if (!chat.events.length && !chat.ready && chats.get(key) === chat) {
        clearTimeout(chat.timeout);
        chats.delete(key);
      }
      throw error;
    }
  }

  return {
    close() {
      closing = true;
      for (const chat of chats.values()) {
        clearTimeout(chat.timeout);
        chat.retire?.();
      }
      chats.clear();
    },
    async resume(tester, chatId, afterSeq, threadId, webSearch) {
      const channel = await open(tester, chatId, threadId, webSearch);
      await channel.resume(afterSeq);
    },
    async send(tester, chatId, frame, webSearch) {
      const channel = await open(tester, chatId);
      return channel.send(frame, webSearch);
    },
    events(tester, chatId, after) {
      const events = chats.get(keyFor(tester, chatId))?.events ?? [];
      return after ? events.slice(events.findIndex((event) => event.clientEventId === after) + 1) : events;
    },
  };
}
