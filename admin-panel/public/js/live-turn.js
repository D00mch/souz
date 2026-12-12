"use strict";

const advancingRuns = new Set();
const clientEventIds = new WeakMap();
const turnTimeout = 15 * 60_000;
const recoveryTimeout = 30_000;

function replyLive(run, content) {
  run.inputs[0].push({text:content});
  run.turnIndex += 1;
  queueLiveMessage(run, content);
  delete run.draft;
}

function queueLiveMessage(run, content) {
  message(run, "You", content);
  run.pendingTurn = {content, clientMessageId:crypto.randomUUID(), deadline:Date.now() + turnTimeout,
    eventOffset:run.events.length};
  run.state = "running";
}

const backendEventNames = {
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

const threadStatusLabels = {
  queued:"Queued", running:"Running", waiting_option:"Waiting for a reply", cancelling:"Stopping…",
  completed:"Completed", cancelled:"Run stopped", failed:"Execution failed", disconnected:"Runtime unavailable",
};

function isLiveConnectionError(error) {
  return error.name === "TimeoutError" || ["chat_socket_unavailable", "chat_socket_timeout", "chat_command_timeout", "backend_unavailable", "Failed to fetch"]
    .includes(error.code ?? error.message);
}

async function readLiveEvents(run, signal) {
  const turn = run.pendingTurn;
  const checkStatus = turn?.executionId && Date.now() >= (turn.nextStatusCheck ?? 0);
  const query = new URLSearchParams({afterSeq:run.cursor ?? 0});
  if (run.lastClientEventId) query.set("afterClientEvent", run.lastClientEventId);
  if (checkStatus) {
    query.set("threadId", turn.executionId);
    if (turn.webSearch) query.set("webSearch", "true");
  }
  const {items, clientEvents = [], threadStatus} = await liveApi("chats/" + run.chatId + "/events?" + query, "GET", undefined, signal);
  if (checkStatus) {
    turn.nextStatusCheck = Date.now() + 2000;
    turn.threadStatus = threadStatus?.threadId === turn.executionId ? threadStatus : null;
  }
  let seen = clientEventIds.get(run);
  if (!seen) {
    seen = new Set(run.events.map((entry) => entry.clientEventId).filter(Boolean));
    clientEventIds.set(run, seen);
  }
  const newClientEvents = clientEvents.filter(({clientEventId}) => {
    if (!clientEventId || seen.has(clientEventId)) return false;
    seen.add(clientEventId);
    return true;
  });
  if (clientEvents.length) run.lastClientEventId = clientEvents.at(-1).clientEventId;
  const newEvents = [...items, ...newClientEvents].sort((a, b) => Date.parse(a.createdAt) - Date.parse(b.createdAt));
  appendLiveEvents(run, newEvents);
  turn.pollDelay = newEvents.length ? 400 : Math.min(2000, (turn.pollDelay ?? 400) + 200);
}

function appendLiveEvents(run, events) {
  for (const entry of events) {
    if (entry.seq != null) run.cursor = Math.max(run.cursor ?? 0, entry.seq);
    const at = Math.max(0, Date.parse(entry.createdAt) - run.started);
    run.events.push({at, title:backendEventNames[entry.type] || entry.type,
      data:entry.payload || {}, backendType:entry.type, executionId:entry.executionId, clientEventId:entry.clientEventId});
    if (entry.type === "assistant.message" && entry.clientEventId && run.pendingTurn?.executionId === entry.executionId &&
        entry.executionId != null)
      run.messages.push({who:"Souz", text:entry.payload.content, at, intermediate:true});
  }
}

function terminalExecutionStatus(type) {
  const status = type?.split(".").at(-1);
  return status === "finished" ? "completed" : status;
}

function saveExecutionDetails(run, turn, execution, terminal, status) {
  const snapshot = turn.threadStatus;
  const detail = {
    id:turn.executionId, status, model:execution?.model, provider:execution?.provider,
    startedAt:execution?.startedAt ?? snapshot?.startedAt,
    finishedAt:execution?.finishedAt ?? snapshot?.finishedAt ?? terminal?.createdAt,
  };
  (run.executions ??= []).push(detail);
  if (detail.model) run.effectiveModel = detail.model;
  const usage = execution?.usage ?? terminal?.data;
  if (!execution && run.manual && !Number.isFinite(usage?.totalTokens)) {
    detail.incomplete = true;
    (run.pendingDetails ??= []).push(run.executions.length);
  }
  if (Number.isFinite(usage?.totalTokens)) {
    run.liveTurns.push({turn:run.executions.length, input:usage.promptTokens,
      output:usage.completionTokens, cached:usage.precachedTokens, total:usage.totalTokens});
    run.liveTokenTotal = (run.liveTokenTotal ?? 0) + usage.totalTokens;
  }
}

function waitError(turn) {
  return new Error(turn.recoverUntil
    ? "The turn finished, but its reply could not be restored. Reopen the chat from History."
    : "The panel stopped waiting. The agent may still be running.");
}

function remainingTime(turn) {
  const ms = Math.min(turn.deadline, turn.recoverUntil ?? Infinity) - Date.now();
  if (ms <= 0) throw waitError(turn);
  return AbortSignal.timeout(ms);
}

async function recoverReply(path, turn, assistantId) {
  if (!assistantId) return;
  let after = turn.messageCursor;
  for (;;) {
    const query = new URLSearchParams({limit:100});
    if (after) query.set("afterSeq", after);
    const {items} = await liveApi(path + "messages?" + query, "GET", undefined, remainingTime(turn));
    const reply = items.find((item) => item.id === assistantId);
    if (reply) return reply.content;
    const next = items.at(-1)?.seq;
    if (items.length && (!Number.isSafeInteger(next) || next <= (after ?? 0)))
      throw new Error("invalid_chat_history_cursor");
    if (items.length) turn.messageCursor = after = next;
    if (items.length < 100) return;
  }
}

async function advanceLive(run) {
  if (advancingRuns.has(run.id) || isTerminal(run)) return;
  advancingRuns.add(run.id);
  const previousCount = run.events.length;
  const previousStatus = run.pendingTurn?.threadStatus?.status;
  let unchanged = false;
  try {
    if (run.state === "waiting") {
      const input = nextRecordedInput(run)?.text ?? proposedTurn(run);
      if (!input || run.stopRequested) return;
      replyLive(run, input);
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
    run.webSearch ??= !demoTrains && (!!run.chatId || panelWebSearchEnabled());
    turn.webSearch ??= run.webSearch && panelWebSearchEnabled();
    if (!run.chatId) {
      const chat = await liveApi("chats", "POST", {requestId:run.id, title:runName(run).slice(0,160), demoTrains,
        webSearch:run.webSearch}, signal);
      run.chatId = chat.id;
      if (run.manual && saveChatReference(run) && !historyView.hidden) renderHistory();
      recordStep(run);
    }
    const path = "chats/" + run.chatId + "/";
    if (!turn.executionId) {
      if (run.manual && turn.userSettings === undefined) {
        turn.userSettings = await liveApi("settings", "GET", undefined, signal).catch(() => null);
        saveManualChat();
      }
      if (run.stopRequested && !turn.submitted) {
        delete run.pendingTurn;
        run.state = "cancelled";
        return;
      }
      // A lost ACK leaves acceptance unknown. Recover the exact receipt before cancelling.
      if (!turn.submitted) {
        turn.submitted = true;
        recordStep(run);
      }
      const result = await liveApi(path + "messages", "POST", {
        content:turn.content, clientMessageId:turn.clientMessageId, model:run.model,
        options:run.liveOptions, webSearch:turn.webSearch,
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
        await liveApi(path + "cancel-active", "POST", cancellation, signal);
        turn.cancelSent = true;
      }
      catch (error) {
        if (isLiveConnectionError(error)) throw error;
        if (error.code !== "thread_already_terminal") throw error;
        turn.cancelSent = true;
      }
    }
    await readLiveEvents(run, signal);
    const terminal = run.events.slice(turn.eventOffset ?? 0).findLast((entry) =>
      entry.executionId === turn.executionId && executionEndEvents.has(entry.backendType));
    const status = terminalExecutionStatus(terminal?.backendType) ?? turn.threadStatus?.status;
    if (!["completed", "failed", "cancelled"].includes(status)) {
      if (turn.threadStatus?.alive === false) {
        saveExecutionDetails(run, turn, null, null, "disconnected");
        throw new Error("The agent runtime stopped responding.");
      }
      if (turn.threadStatus?.alive) delete turn.pollStarted;
      else if (Date.now() - (turn.pollStarted ??= Date.now()) > 180000) throw waitError(turn);
      delete turn.connectionRetries;
      turn.eventOffset = run.events.length;
      unchanged = previousCount === run.events.length && previousStatus === status;
      return;
    }
    const payload = terminal?.data ?? {};
    if (status === "completed" && typeof payload.response !== "string")
      turn.recoverUntil ??= Date.now() + recoveryTimeout;
    const execution = await liveApi(path + "executions/" + turn.executionId, "GET", undefined, remainingTime(turn)).catch(() => null);
    if (status === "failed") {
      saveExecutionDetails(run, turn, execution, terminal, status);
      const code = execution?.errorCode ?? payload.errorCode ?? payload.error?.code ?? turn.threadStatus?.error?.code;
      const detail = execution?.errorMessage ?? payload.error?.message ?? payload.message ?? turn.threadStatus?.error?.message;
      throw new Error([detail, code].filter(Boolean).join(" · ") || "execution_failed");
    }
    if (status === "cancelled") {
      saveExecutionDetails(run, turn, execution, terminal, status);
      delete run.pendingTurn;
      run.state = "cancelled";
      return;
    }
    let response = payload.response;
    if (typeof response !== "string") {
      const assistantId = execution?.assistantMessageId ?? payload.assistantMessageId;
      response = await recoverReply(path, turn, assistantId);
      if (typeof response !== "string") {
        turn.pollDelay = 2000;
        return;
      }
    }
    saveExecutionDetails(run, turn, execution, terminal, status);
    if (response) message(run, "Souz", response);
    delete run.pendingTurn;
    if (run.stopRequested && !run.manual) {
      run.state = "cancelled";
    } else if (run.manual) {
      run.results = [{observed:response ?? ""}];
      run.state = "completed";
    } else if (proposedTurn(run)) {
      run.state = "waiting";
    } else {
      run.results = [{observed:response ?? ""}];
      finishDemoTrainRun(run, response);
    }
  } catch (error) {
    const turn = run.pendingTurn;
    const expired = turn && Date.now() >= Math.min(turn.deadline, turn.recoverUntil ?? Infinity);
    if (!expired && turn && isLiveConnectionError(error) && (turn.connectionRetries ?? 0) < 3) {
      turn.connectionRetries = (turn.connectionRetries ?? 0) + 1;
      turn.pollDelay = 400 * 2 ** (turn.connectionRetries - 1);
      return;
    }
    run.state = "failed";
    run.liveError = expired ? waitError(turn).message :
      run.stopRequested && turn?.submitted && !turn.cancelSent
        ? "Cancellation could not be confirmed. The agent may still be running." : error.message;
  } finally {
    advancingRuns.delete(run.id);
    run.elapsed = Date.now() - run.started;
    if (unchanged) scheduleStep(run);
    else recordStep(run);
  }
}

function finishDemoTrainRun(run, response) {
  const calls = run.events.filter((entry) => entry.data.simulated === true && entry.data.name === "demo.trains");
  const schedule = calls.some((entry) => entry.backendType === "tool.call.finished" &&
    entry.data.arguments?.operation === "schedule" && entry.data.resultPreview?.simulated);
  if (run.key === "demo-trains-error") {
    const ticketError = calls.some((entry) => entry.backendType === "tool.call.failed" &&
      entry.data.resultPreview?.error?.code === "demo_ticket_service_unavailable");
    const message = ticketError ? "The test ticket service is unavailable." : "The agent did not trigger the test ticket error.";
    throw new Error(message);
  }
  run.graded = true;
  run.verdict = schedule && /\bDEMO-202\b/i.test(response ?? "") && /\b14:20\b/.test(response ?? "") ? "pass" : "fail";
  run.state = "completed";
}

function renderLiveUsage(run) {
  document.querySelector("#review-tokens").textContent = numberText(run.liveTokenTotal);
  const rows = new Map((run.executions ?? []).map((execution, index) => [index + 1, {
    time:executionDuration(execution),
  }]));
  for (const {turn, input, output, cached, total} of run.liveTurns)
    rows.set(turn, {...rows.get(turn), input, output, cached, total});
  document.querySelector("#review-call-list").innerHTML = rows.size
    ? miniTable(["Turn","Execution time","Input","Output","Cached input","Total tokens"],
      [...rows].map(([turn, {time,input,output,cached,total}]) =>
        [numberText(turn), duration(time), ...[input,output,cached,total].map(numberText)]))
    : t("Usage has not been reported yet.");
}
