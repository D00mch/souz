import type { ChatEvent, Tester } from "../shared/panel.ts";
import { activeStandConnections } from "./stand-connections.ts";
import { RequestError } from "./http.ts";
import { frameSchema, toolCall, type Ack, type Command, type ToolResult } from "./protocol.ts";
import { randomUUID } from "node:crypto";
import { polzaSearchAvailable, searchWithPolza, webSearchTool } from "./web-search.ts";
import { demoTrainTool, runDemoTrainTool } from "./demo-trains.ts";

const clientType = "backend";
const timeoutMs = 12_000;
const idleMs = 300_000;
const maxChats = 128;
const maxTools = 16;
const maxCommands = 32;

type Owner = Pick<Tester, "id">;
type Socket = Pick<WebSocket, "addEventListener" | "send" | "close" | "readyState">;
type Channel = {
  send(frame:Command, webSearch?:boolean):Promise<Ack>;
  resume(afterSeq:number):Promise<Ack> | undefined;
};
type Chat = {
  owner:string, events:ChatEvent[], cursor:number, webSearchEnabled?:boolean, ready?:Promise<Channel>,
  timeout?:NodeJS.Timeout, retire?:()=>void, revokeSearch?:()=>void,
};
type Tool = {
  summary:{toolCallId:string, name:string}, threadId:string, started:number,
  controller:AbortController, timer?:NodeJS.Timeout, result?:ToolResult,
};

export function souzChats(backend:string, verifyOwner:(owner:Owner, id:string)=>Promise<unknown>,
  connect:(url:string)=>Socket = url => new WebSocket(url)) {
  const chats = new Map<string, Chat>();
  const searchDisabledOwners = new Set<string>();
  let closing = false;
  const endpoint = backend.replace(/^http/, "ws") + "/v1/ws?clientType=" + clientType;
  const keyFor = (tester:Owner, chatId:string) => JSON.stringify([tester.id, chatId]);

  async function open(tester:Owner, chatId:string, threadId?:string, webSearchEnabled?:boolean):Promise<Channel> {
    if (closing) throw new RequestError(503, "chat_socket_unavailable");
    const key = keyFor(tester, chatId);
    const chat:Chat = chats.get(key) ?? {owner:tester.id, events:[], cursor:0};
    if (!chats.has(key)) {
      if (chats.size >= maxChats) throw new RequestError(503, "chat_capacity");
      chats.set(key, chat);
    }
    const setWebSearch = (id:string|undefined, allowed?:boolean) => {
      if (!id || allowed === undefined) return;
      chat.webSearchEnabled = allowed && !searchDisabledOwners.has(tester.id);
    };
    setWebSearch(threadId, webSearchEnabled);
    if (chat.ready) return chat.ready;
    const pending = new Map<string, {
      text:string, kind:Command["kind"], webSearch?:boolean, result:Promise<Ack>,
      resolve:(ack:Ack)=>void, reject:(reason:Error)=>void,
    }>();
    const toolResults = new Map<string, Tool>();
    chat.revokeSearch = () => {
      for (const call of toolResults.values())
        if (call.summary.name === webSearchTool.name) call.controller.abort();
    };
    let subscribed = false;
    let subscribing:Promise<Ack> | undefined;
    let disconnected = false;
    const unavailable = () => new RequestError(502, "chat_socket_unavailable");
    const record = (event:ChatEvent) => {
      chat.events.push({...event, clientEventId:randomUUID()});
      if (chat.events.length > 128) chat.events.shift();
    };
    const recordToolResult = (call:Tool, result:ToolResult | {error:{code:string}}) => {
      const status = "status" in result ? result.status : "failed";
      record({type:status === "succeeded" ? "tool.call.finished" : status === "timed_out"
        ? "tool.call.timed_out" : "tool.call.failed", executionId:call.threadId, createdAt:new Date().toISOString(),
        payload:{...call.summary, status, durationMs:Math.round(performance.now() - call.started),
          resultPreview:"status" in result && result.status === "succeeded" ? result.result : result}});
    };
    const releaseTool = (key:string) => {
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
        chat.retire?.();
      }, idleMs).unref();
    };
    const ready = async () => {
      await verifyOwner(tester, chatId);
      if (closing) throw unavailable();
      const socket = connect(endpoint);
      const disconnect = () => {
        if (disconnected) return;
        disconnected = true;
        if (chat.ready === connection) {
          chat.ready = undefined;
          chat.retire = undefined;
        }
        for (const {reject} of pending.values()) reject(unavailable());
        for (const id of toolResults.keys())
          recordToolResult(releaseTool(id)!, {error:{code:"chat_socket_unavailable"}});
      };
      const retire = () => {
        disconnect();
        socket.close();
      };
      chat.retire = retire;
      socket.addEventListener("close", disconnect, {once:true});
      socket.addEventListener("error", disconnect, {once:true});
      const opened = new Promise<void>((resolve, reject) => {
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
        if (disconnected || typeof data !== "string") return;
        let raw:unknown;
        try { raw = JSON.parse(data); }
        catch { retire(); return; }
        const frame = frameSchema.safeParse(raw).data;
        if (!frame || frame.chatId !== chatId) return;
        if (frame.kind === "ack") {
          if (frame.toolCallId) {
            const call = releaseTool(frame.threadId + "/" + frame.toolCallId);
            if (call?.result && !frame.duplicate) recordToolResult(call, frame.status === "accepted"
              ? call.result : {error:frame.error ?? {code:"chat_command_rejected"}});
            return;
          }
          const request = frame.requestId && pending.get(frame.requestId);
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
        if (frame.kind === "status") {
          const {status, alive, acceptsInput, error} = frame;
          record({type:frame.type, executionId:frame.threadId, createdAt:frame.observedAt,
            payload:{status, alive, acceptsInput, error}});
          return;
        }
        // Only browser activity renews the lease, even if an abandoned thread keeps streaming.
        if (frame.seq !== null) {
          chat.cursor = Math.max(chat.cursor, frame.seq);
          if (["thread.completed", "thread.failed", "thread.cancelled"].includes(frame.type)) {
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
        if (frame.type !== "tool.call.started" || !frame.threadId) return;
        const payload = toolCall.safeParse(frame.payload).data;
        if (!payload) return;
        const {toolCallId, name, arguments:args, deadlineAt} = payload;
        const id = frame.threadId + "/" + toolCallId;
        if (toolResults.has(id)) return;
        const remaining = Date.parse(deadlineAt ?? "") - Date.now();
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
        const call:Tool = {summary, threadId:frame.threadId, started:performance.now(), controller:new AbortController()};
        const expire = () => {
          if (releaseTool(id)) recordToolResult(call, {status:"timed_out", error:{code:"client_tool_timeout"}});
        };
        call.timer = setTimeout(expire, budget);
        toolResults.set(id, call);
        record({type:frame.type, executionId:frame.threadId, createdAt:frame.createdAt,
          payload:{...summary, query:name === webSearchTool.name && typeof args?.query === "string" ? args.query : undefined, deadlineAt}});
        let result:ToolResult;
        // Cross-channel calls carry a correlation UUID, independent of this chat's local turn.
        const webSearchAllowed = chat.webSearchEnabled === true;
        if (name === webSearchTool.name && webSearchAllowed) result = await searchWithPolza(args?.query, call.controller.signal);
        else if (name === demoTrainTool.name) result = runDemoTrainTool(args);
        else if (name === "orion.tools.list") {
          const available = webSearchAllowed && await activeStandConnections()
            .then(({items}) => polzaSearchAvailable(items)).catch(() => false) && chat.webSearchEnabled === true;
          const tools = available ? [webSearchTool] : [];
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
      const send = async (frame:Command, webSearch?:boolean) => {
        if (disconnected || socket.readyState !== WebSocket.OPEN) throw unavailable();
        refresh();
        const text = JSON.stringify({...frame, chatId});
        const request = pending.get(frame.requestId);
        if (request) {
          if (request.text !== text) throw new RequestError(409, "chat_request_conflict");
          return request.result;
        }
        if (pending.size >= maxCommands) throw new RequestError(503, "chat_capacity");
        const {promise, resolve, reject} = Promise.withResolvers<Ack>();
        const timeout = setTimeout(() => {
          reject(new RequestError(504, "chat_command_timeout"));
          retire();
        }, timeoutMs);
        const result = promise.finally(() => {
          clearTimeout(timeout);
          pending.delete(frame.requestId);
        });
        pending.set(frame.requestId, {resolve, reject, result, text, webSearch, kind:frame.kind});
        try { socket.send(text); }
        catch { retire(); }
        return result;
      };
      // Souz subscribes accepted submissions to live events. Only reconnects need replay.
      return {
        send,
        resume(afterSeq:number) {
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
    setWebSearchEnabled(tester:Owner, enabled:boolean) {
      if (enabled) searchDisabledOwners.delete(tester.id);
      else {
        // Revocation overrides stale browser polls and submissions still awaiting their ACK.
        searchDisabledOwners.add(tester.id);
        for (const chat of chats.values()) {
          if (chat.owner !== tester.id) continue;
          chat.webSearchEnabled = false;
          chat.revokeSearch?.();
        }
      }
    },
    close() {
      closing = true;
      for (const chat of chats.values()) {
        clearTimeout(chat.timeout);
        chat.retire?.();
      }
      chats.clear();
    },
    async resume(tester:Owner, chatId:string, afterSeq:number, threadId:string, webSearch?:boolean) {
      const channel = await open(tester, chatId, threadId, webSearch);
      await channel.resume(afterSeq);
    },
    async send(tester:Owner, chatId:string, frame:Command, webSearch?:boolean) {
      const channel = await open(tester, chatId);
      return channel.send(frame, webSearch);
    },
    events(tester:Owner, chatId:string, after?:string|null) {
      const events = chats.get(keyFor(tester, chatId))?.events ?? [];
      return after ? events.slice(events.findIndex((event) => event.clientEventId === after) + 1) : events;
    },
  };
}
