import { z } from "zod";
import { errorCode, errorMessage, type ChatEvent } from "../../shared/panel.ts";
import type { PanelApi } from "./api.ts";
import { finishExecution } from "./executions.ts";
import { proposedTurn, scriptedReply } from "./scenarios.ts";
import { isTerminal, terminalEvents, type ManualRun, type PendingTurn,
  type Run, type ScenarioRun } from "./runs.ts";

type TurnActions = {
  api:PanelApi, recordStep:(run:Run)=>void, scheduleStep:(run:Run)=>void,
  panelWebSearchEnabled:()=>boolean|undefined, runName:(run:Run)=>string,
  archiveChat:(run:ManualRun)=>void,
};

export const advancingRuns = new Set<string>();
const clientEventIds = new WeakMap<Run, Set<string>>();
const turnTimeout = 15 * 60_000;
const recoveryTimeout = 30_000;

export function queueLiveMessage(run:Run, content:string) {
  if (!run.manual) delete run.draft;
  run.messages.push({who:"You", text:content, at:run.elapsed});
  run.pendingTurn = {content, clientMessageId:crypto.randomUUID(), deadline:Date.now() + turnTimeout,
    eventOffset:run.events.length};
  run.state = "running";
}

const backendEventNames:Record<string,string> = {
  "assistant.message":"Intermediate message",
  "message.created":"Message saved",
  "execution.started":"Execution started",
  "execution.finished":"Execution completed",
  "execution.failed":"Execution failed",
  "execution.cancelled":"Run stopped",
  "thread.completed":"Execution completed",
  "thread.failed":"Execution failed",
  "thread.cancelled":"Run stopped",
  "thread.status":"Thread status",
  "tool.call.started":"Tool call started",
  "tool.call.finished":"Tool call finished",
  "tool.call.failed":"Tool call failed",
  "tool.call.timed_out":"Tool call timed out",
};

function isLiveConnectionError(error:unknown) {
  if (!(error instanceof Error)) return false;
  return error.name === "TimeoutError" || ["chat_socket_unavailable", "chat_socket_timeout", "chat_command_timeout", "backend_unavailable", "Failed to fetch"]
    .includes(errorCode(error) ?? error.message);
}

async function readLiveEvents(api:PanelApi, run:Run, turn:PendingTurn, signal:AbortSignal, searchEnabled:boolean|undefined) {
  const checkStatus = Date.now() >= (turn.nextStatusCheck ?? 0) && turn.executionId;
  const query = new URLSearchParams({afterSeq:String(run.cursor ?? 0)});
  if (run.lastClientEventId) query.set("afterClientEvent", run.lastClientEventId);
  if (checkStatus) {
    query.set("threadId", checkStatus);
    if (turn.webSearch && searchEnabled !== false) query.set("webSearch", "true");
  }
  const {items, clientEvents = [], threadStatus} = await api.events("chats/" + run.chatId + "/", query, signal);
  if (checkStatus) {
    turn.nextStatusCheck = Date.now() + 2000;
    turn.threadStatus = threadStatus?.threadId === turn.executionId ? threadStatus : null;
  }
  let seen = clientEventIds.get(run);
  if (!seen) {
    seen = new Set(run.events.map((entry) => entry.clientEventId).filter(id => id !== undefined));
    clientEventIds.set(run, seen);
  }
  const newClientEvents = clientEvents.filter(({clientEventId}) => {
    if (!clientEventId || seen.has(clientEventId)) return false;
    seen.add(clientEventId);
    return true;
  });
  if (clientEvents.length) run.lastClientEventId = clientEvents.at(-1)?.clientEventId;
  // Filter against the previous cursor before mixing in wall-clock ordered live events.
  const durable = items.filter(item => item.seq == null || item.seq > (run.cursor ?? 0));
  const newEvents = [...durable, ...newClientEvents].sort((a, b) => Date.parse(a.createdAt) - Date.parse(b.createdAt));
  appendLiveEvents(run, newEvents);
  turn.pollDelay = newEvents.length ? 400 : Math.min(2000, (turn.pollDelay ?? 400) + 200);
}

export function appendLiveEvents(run:Run, events:ChatEvent[]) {
  for (const entry of events) {
    if (entry.seq != null) run.cursor = Math.max(run.cursor ?? 0, entry.seq);
    const at = Math.max(0, Date.parse(entry.createdAt) - run.started);
    run.events.push({at, title:backendEventNames[entry.type] || entry.type,
      data:entry.payload, createdAt:entry.createdAt, backendType:entry.type, executionId:entry.executionId, clientEventId:entry.clientEventId});
    if (entry.type === "assistant.message" && entry.clientEventId && run.pendingTurn?.executionId === entry.executionId &&
        entry.executionId != null && typeof entry.payload.content === "string")
      run.messages.push({who:"Souz", text:entry.payload.content, at, intermediate:true});
  }
}

function waitError(turn:PendingTurn) {
  return new Error(turn.recoverUntil
    ? "The turn finished, but its reply could not be restored. Reopen the chat from History."
    : "The panel stopped waiting. The agent may still be running.");
}

function remainingTime(turn:PendingTurn) {
  const ms = Math.min(turn.deadline ?? Infinity, turn.recoverUntil ?? Infinity) - Date.now();
  if (ms <= 0) throw waitError(turn);
  return AbortSignal.timeout(ms);
}

async function recoverReply(api:PanelApi, path:string, turn:PendingTurn, assistantId?:string|null) {
  if (!assistantId) return;
  let after = turn.messageCursor;
  for (;;) {
    const query = new URLSearchParams({limit:"100"});
    if (after) query.set("afterSeq", String(after));
    const {items} = await api.messages(path, query, remainingTime(turn));
    const reply = items.find((item) => item.id === assistantId);
    if (reply) return reply.content;
    const next = items.at(-1)?.seq;
    if (items.length && (next === undefined || next <= (after ?? 0)))
      throw new Error("invalid_chat_history_cursor");
    if (items.length) turn.messageCursor = after = next;
    if (items.length < 100) return;
  }
}

export async function advanceLive(run:Run, actions:TurnActions) {
  const {api, recordStep, scheduleStep, archiveChat, panelWebSearchEnabled, runName} = actions;
  if (advancingRuns.has(run.id) || isTerminal(run)) return;
  advancingRuns.add(run.id);
  const previousCount = run.events.length;
  const previousStatus = run.pendingTurn?.threadStatus?.status;
  let unchanged = false;
  try {
    if (!run.manual && run.state === "waiting") {
      const input = scriptedReply(run);
      if (!input || run.stopRequested) return;
      queueLiveMessage(run, input);
      recordStep(run);
    }
    const turn = run.pendingTurn;
    if (!turn) return;
    turn.deadline ??= Date.now() + turnTimeout;
    if (run.stopRequested && !turn.submitted && !turn.executionId) {
      delete run.pendingTurn;
      run.state = "cancelled";
      return;
    }
    const signal = remainingTime(turn);
    const demoTrains = !run.manual;
    run.webSearch ??= !demoTrains && (!!run.chatId || panelWebSearchEnabled() === true);
    turn.webSearch = (turn.webSearch ?? run.webSearch) && panelWebSearchEnabled() !== false;
    if (!run.chatId) {
      const chat = await api.create({requestId:run.id, title:runName(run).slice(0,160), demoTrains,
        webSearch:run.webSearch}, signal);
      run.chatId = chat.id;
      recordStep(run);
    }
    const path = "chats/" + run.chatId + "/";
    if (!turn.executionId) {
      if (run.manual && turn.userSettings === undefined) {
        turn.userSettings = await api.settings(signal).catch(() => null);
      }
      if (run.stopRequested && !turn.submitted) {
        delete run.pendingTurn;
        run.state = "cancelled";
        return;
      }
      // A lost ACK leaves acceptance unknown. Recover the exact receipt before cancelling.
      if (!turn.submitted) {
        turn.submitted = true;
        if (run.manual) archiveChat(run);
        recordStep(run);
      }
      const result = await api.submit(path, {
        content:turn.content, clientMessageId:turn.clientMessageId, model:run.model,
        options:run.liveOptions, webSearch:turn.webSearch && panelWebSearchEnabled() !== false,
      }, signal);
      turn.executionId = result.execution.id;
      if (run.manual) {
        run.latestUserSettings = turn.userSettings;
        delete turn.userSettings;
      }
      recordStep(run);
    }
    if (run.stopRequested && !turn.cancelSent) {
      const cancellation = {threadId:turn.executionId, requestId:turn.cancelRequestId ??= crypto.randomUUID()};
      recordStep(run);
      try {
        await api.cancel(path, cancellation, signal);
      } catch (error) {
        if (errorCode(error) !== "thread_already_terminal") throw error;
      }
      turn.cancelSent = true;
    }
    await readLiveEvents(api, run, turn, signal, panelWebSearchEnabled());
    const terminal = run.events.slice(turn.eventOffset ?? 0).findLast((entry) =>
      entry.executionId === turn.executionId && terminalEvents.has(entry.backendType ?? ""));
    const status = terminalEvents.get(terminal?.backendType ?? "") ?? turn.threadStatus?.status;
    if (status !== "completed" && status !== "failed" && status !== "cancelled") {
      if (turn.threadStatus?.alive === false) {
        finishExecution(run, turn.executionId, "disconnected", null);
        throw new Error("The agent runtime stopped responding.");
      }
      if (turn.threadStatus?.alive) delete turn.pollStarted;
      else if (Date.now() - (turn.pollStarted ??= Date.now()) > 180000) throw waitError(turn);
      delete turn.connectionRetries;
      turn.eventOffset = run.events.length;
      unchanged = previousCount === run.events.length && previousStatus === status;
      return;
    }
    const payload = terminal?.data;
    if (status === "completed" && typeof payload?.response !== "string")
      turn.recoverUntil ??= Date.now() + recoveryTimeout;
    const execution = await api.execution(path + "executions/" + turn.executionId, remainingTime(turn)).catch(() => null);
    if (status === "failed") {
      finishExecution(run, turn.executionId, status, execution, terminal);
      const code = execution?.errorCode ?? payload?.errorCode ?? payload?.error?.code ?? turn.threadStatus?.error?.code;
      const detail = execution?.errorMessage ?? payload?.error?.message ?? payload?.message ?? turn.threadStatus?.error?.message;
      throw new Error([detail, code].filter(Boolean).join(" · ") || "execution_failed");
    }
    if (status === "cancelled") {
      finishExecution(run, turn.executionId, status, execution, terminal);
      delete run.pendingTurn;
      run.state = "cancelled";
      return;
    }
    let response = payload?.response;
    if (typeof response !== "string") {
      const assistantId = execution?.assistantMessageId ?? payload?.assistantMessageId;
      response = await recoverReply(api, path, turn, assistantId);
      if (typeof response !== "string") {
        turn.pollDelay = 2000;
        return;
      }
    }
    finishExecution(run, turn.executionId, status, execution, terminal);
    if (response) run.messages.push({who:"Souz", text:response, at:run.elapsed});
    delete run.pendingTurn;
    if (run.stopRequested && !run.manual) {
      run.state = "cancelled";
    } else if (!run.manual && proposedTurn(run)) {
      run.state = "waiting";
    } else {
      if (run.manual) run.state = "completed";
      else finishDemoTrainRun(run, response);
    }
  } catch (error) {
    const turn = run.pendingTurn;
    const expired = turn && Date.now() >= Math.min(turn.deadline ?? Infinity, turn.recoverUntil ?? Infinity);
    if (!expired && turn && isLiveConnectionError(error) && (turn.connectionRetries ?? 0) < 3) {
      turn.connectionRetries = (turn.connectionRetries ?? 0) + 1;
      turn.pollDelay = 400 * 2 ** (turn.connectionRetries - 1);
      return;
    }
    run.state = "failed";
    run.liveError = expired ? waitError(turn).message :
      run.stopRequested && turn?.submitted && !turn.cancelSent
        ? "Cancellation could not be confirmed. The agent may still be running." : errorMessage(error);
  } finally {
    advancingRuns.delete(run.id);
    run.elapsed = Date.now() - run.started;
    if (unchanged) scheduleStep(run);
    else recordStep(run);
  }
}

const preview = z.object({
  simulated:z.boolean().optional(), error:z.object({code:z.string()}).optional(), tools:z.array(z.unknown()).optional(),
});
export function resultPreview(value:unknown) {
  return preview.safeParse(value).data;
}

function finishDemoTrainRun(run:ScenarioRun, response:string) {
  const calls = run.events.filter((entry) => entry.data.simulated === true && entry.data.name === "demo.trains");
  const schedule = calls.some((entry) => entry.backendType === "tool.call.finished" &&
    z.object({operation:z.literal("schedule")}).safeParse(entry.data.arguments).success && resultPreview(entry.data.resultPreview)?.simulated);
  if (run.key === "demo-trains-error") {
    const ticketError = calls.some((entry) => entry.backendType === "tool.call.failed" &&
      resultPreview(entry.data.resultPreview)?.error?.code === "demo_ticket_service_unavailable");
    const message = ticketError ? "The test ticket service is unavailable." : "The agent did not trigger the test ticket error.";
    throw new Error(message);
  }
  run.graded = true;
  run.verdict = schedule && /\bDEMO-202\b/i.test(response) && /\b14:20\b/.test(response) ? "pass" : "fail";
  run.state = "completed";
}
