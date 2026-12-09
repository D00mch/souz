import { randomUUID } from "node:crypto";
import { searchWithPolza, webSearchTool } from "./web-search.mjs";

const clientType = "backend";
const timeoutMs = 12_000;
const idleMs = 300_000;

export function souzChats(backend, verifyOwner, RequestError) {
  const chats = new Map();
  const endpoint = backend.replace(/^http/, "ws") + "/v1/ws?clientType=" + clientType;
  const keyFor = (tester, chatId) => JSON.stringify([tester.id, chatId]);

  async function open(tester, chatId) {
    const key = keyFor(tester, chatId);
    let chat = chats.get(key);
    if (chat?.ready) return chat.ready;
    if (!chat) {
      chat = {events:[]};
      chats.set(key, chat);
    }
    const pending = new Map();
    const toolResults = new Map();
    let socket;
    const unavailable = () => new RequestError(502, "chat_socket_unavailable");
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
            const result = toolResults.get(frame.toolCallId);
            toolResults.delete(frame.toolCallId);
            if (result && frame.status === "accepted" && !frame.duplicate) {
              chat.events.push(result);
              if (chat.events.length > 128) chat.events.shift();
            }
            return;
          }
          const request = pending.get(frame.requestId);
          if (request) {
            if (frame.status === "accepted") request.resolve(frame);
            else request.reject(new RequestError(409, frame.error?.code || "chat_command_rejected"));
          }
          return;
        }
        if (frame.kind !== "event") return;
        refresh();
        if (frame.seq !== null) return;
        if (frame.type === "assistant.message" && typeof frame.payload?.content === "string" && frame.payload.content.trim()) {
          chat.events.push({type:frame.type, executionId:frame.threadId, createdAt:frame.createdAt, clientEventId:randomUUID(),
            payload:{content:frame.payload.content}});
          if (chat.events.length > 128) chat.events.shift();
          return;
        }
        if (frame.type !== "tool.call.started") return;
        const {toolCallId, name, arguments:args} = frame.payload;
        if (toolResults.has(toolCallId)) return;
        toolResults.set(toolCallId, null);
        let result;
        if (name === webSearchTool.name) result = await searchWithPolza(args?.query);
        else if (name === "orion.tools.list") result = {status:"succeeded", result:{tools:[webSearchTool]}};
        else result = {status:"failed", error:{code:"client_tool_unavailable", message:"This panel does not supply the requested device tool."}};
        if (socket.readyState !== WebSocket.OPEN) {
          toolResults.delete(toolCallId);
          return;
        }
        toolResults.set(toolCallId, {type:"tool.call.finished", executionId:frame.threadId, createdAt:frame.createdAt,
          payload:{toolCallId, name, resultPreview:result.result ?? result}});
        if (socket.readyState === WebSocket.OPEN)
          socket.send(JSON.stringify({kind:"tool.result", chatId, threadId:frame.threadId, toolCallId, ...result}));
      });
      await opened;
      return async (frame) => {
        if (socket.readyState !== WebSocket.OPEN) throw unavailable();
        refresh();
        const text = JSON.stringify({...frame, chatId});
        let request = pending.get(frame.requestId);
        if (request) {
          if (request.text !== text) throw new RequestError(409, "chat_request_conflict");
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
        pending.set(frame.requestId, {...request, result, text});
        try { socket.send(text); }
        catch { request.reject(unavailable()); }
        return result;
      };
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
    async send(tester, chatId, frame) {
      const send = await open(tester, chatId);
      return send(frame);
    },
    events: (tester, chatId) => chats.get(keyFor(tester, chatId))?.events ?? [],
  };
}
