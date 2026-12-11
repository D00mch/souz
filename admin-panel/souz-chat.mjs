import { randomUUID } from "node:crypto";
import { polzaSearchAvailable, searchWithPolza, webSearchTool } from "./web-search.mjs";
import { demoTrainTool, runDemoTrainTool } from "./demo-trains.mjs";

const clientType = "backend";
const timeoutMs = 12_000;
const idleMs = 300_000;

export function souzChats(backend, verifyOwner, RequestError) {
  const chats = new Map();
  const endpoint = backend.replace(/^http/, "ws") + "/v1/ws?clientType=" + clientType;
  const keyFor = (tester, chatId) => JSON.stringify([tester.id, chatId]);

  async function open(tester, chatId, afterSeq = 0, threadId, webSearchEnabled) {
    const key = keyFor(tester, chatId);
    let chat = chats.get(key);
    if (!chat) {
      chat = {events:[], cursor:0, webSearchThreads:new Set()};
      chats.set(key, chat);
    }
    const setWebSearch = (id, allowed) => {
      if (!id || allowed === undefined) return;
      if (allowed) chat.webSearchThreads.add(id);
      else chat.webSearchThreads.delete(id);
    };
    setWebSearch(threadId, webSearchEnabled);
    if (chat.ready) return chat.ready;
    const pending = new Map();
    const toolResults = new Map();
    let socket;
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
    const refresh = () => {
      clearTimeout(chat.timeout);
      chat.timeout = setTimeout(() => {
        socket?.close();
        if (chats.get(key) === chat) chats.delete(key);
      }, idleMs).unref();
    };
    const ready = async () => {
      await verifyOwner(tester, chatId);
      socket = new WebSocket(endpoint);
      const disconnect = () => {
        if (chat.ready === connection) chat.ready = undefined;
        for (const {reject} of pending.values()) reject(unavailable());
        for (const call of toolResults.values()) {
          recordToolResult(call, null, {code:"chat_socket_unavailable"});
        }
        toolResults.clear();
      };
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
        if (frame.chatId !== chatId) return;
        if (frame.kind === "ack") {
          if (frame.toolCallId) {
            const call = toolResults.get(frame.toolCallId);
            toolResults.delete(frame.toolCallId);
            if (call?.result && !frame.duplicate) recordToolResult(call, call.result,
              frame.status === "accepted" ? undefined : frame.error ?? {code:"chat_command_rejected"});
            return;
          }
          const request = pending.get(frame.requestId);
          if (request) {
            if (frame.status === "accepted") {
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
        refresh();
        if (frame.seq !== null) {
          if (Number.isSafeInteger(frame.seq)) chat.cursor = Math.max(chat.cursor, frame.seq);
          if (["thread.completed", "thread.failed", "thread.cancelled"].includes(frame.type))
            chat.webSearchThreads.delete(frame.threadId);
          return;
        }
        if (frame.type === "assistant.message" && typeof frame.payload?.content === "string" && frame.payload.content.trim()) {
          record({type:frame.type, executionId:frame.threadId, createdAt:frame.createdAt,
            payload:{content:frame.payload.content}});
          return;
        }
        if (frame.type !== "tool.call.started") return;
        const {toolCallId, name, arguments:args} = frame.payload;
        if (toolResults.has(toolCallId)) return;
        const summary = name === demoTrainTool.name ? {toolCallId, name, simulated:true, arguments:args} : {toolCallId, name};
        const call = {summary, threadId:frame.threadId, started:performance.now()};
        toolResults.set(toolCallId, call);
        record({type:frame.type, executionId:frame.threadId, createdAt:frame.createdAt,
          payload:{...summary, query:name === webSearchTool.name ? args?.query : undefined, deadlineAt:frame.payload.deadlineAt}});
        let result;
        const webSearchAllowed = chat.webSearchThreads.has(frame.threadId);
        if (name === webSearchTool.name && webSearchAllowed) result = await searchWithPolza(args?.query);
        else if (name === demoTrainTool.name) result = runDemoTrainTool(args);
        else if (name === "orion.tools.list") {
          const tools = webSearchAllowed && await polzaSearchAvailable() ? [webSearchTool] : [];
          result = {status:"succeeded", result:{tools}};
        }
        else result = {status:"failed", error:{code:"client_tool_unavailable", message:"This panel does not supply the requested device tool."}};
        if (!toolResults.has(toolCallId)) return;
        call.result = result;
        try {
          socket.send(JSON.stringify({kind:"tool.result", chatId, threadId:frame.threadId, toolCallId, ...result}));
        } catch {
          toolResults.delete(toolCallId);
          recordToolResult(call, null, {code:"chat_socket_unavailable"});
        }
      });
      await opened;
      const send = async (frame, webSearch) => {
        if (socket.readyState !== WebSocket.OPEN) throw unavailable();
        refresh();
        const text = JSON.stringify({...frame, chatId});
        let request = pending.get(frame.requestId);
        if (request) {
          if (request.text !== text || request.webSearch !== webSearch) throw new RequestError(409, "chat_request_conflict");
          return request.result;
        }
        let timeout;
        const result = new Promise((resolve, reject) => {
          request = {resolve, reject};
          timeout = setTimeout(() => reject(new RequestError(504, "chat_command_timeout")), timeoutMs);
        }).finally(() => {
          clearTimeout(timeout);
          pending.delete(frame.requestId);
        });
        pending.set(frame.requestId, {...request, result, text, webSearch});
        try { socket.send(text); }
        catch { request.reject(unavailable()); }
        return result;
      };
      try {
        await send({kind:"chat.subscribe", requestId:randomUUID(), afterSeq:Math.max(chat.cursor, afterSeq)});
      } catch (error) {
        socket.close();
        throw error;
      }
      return send;
    };
    refresh();
    const connection = ready();
    chat.ready = connection;
    try { return await connection; }
    catch (error) {
      if (chat.ready === connection) chat.ready = undefined;
      throw error;
    }
  }

  return {
    async resume(tester, chatId, afterSeq, threadId, webSearch) {
      await open(tester, chatId, afterSeq, threadId, webSearch);
    },
    async send(tester, chatId, frame, webSearch) {
      const send = await open(tester, chatId);
      return send(frame, webSearch);
    },
    events: (tester, chatId) => chats.get(keyFor(tester, chatId))?.events ?? [],
  };
}
