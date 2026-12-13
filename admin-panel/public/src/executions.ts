import type { ChatEvent, Execution } from "../../shared/panel.ts";
import type { PanelApi } from "./api.ts";
import { terminalEvents, type Detail, type ManualRun, type Run, type Trace } from "./runs.ts";

function addUsage(run:Run, usage:Run["liveTurns"][number]) {
  run.liveTurns.push(usage);
  run.liveTokenTotal = (run.liveTokenTotal ?? 0) + usage.total;
}

function applyExecution(run:Run, turn:number, data:Execution|null, terminal?:Trace) {
  const detail = run.executions![turn - 1];
  if (data) {
    detail.model = data.model;
    detail.provider = data.provider;
    detail.startedAt = data.startedAt ?? detail.startedAt;
    detail.finishedAt = data.finishedAt ?? detail.finishedAt;
    delete detail.incomplete;
  }
  const usage = data?.usage ?? terminal?.data;
  if (usage?.totalTokens != null) {
    addUsage(run, {turn, input:usage.promptTokens, output:usage.completionTokens,
      cached:usage.precachedTokens, total:usage.totalTokens});
  } else if (!data && run.manual) {
    detail.incomplete = true;
    (run.pendingDetails ??= []).push(turn);
  }
}

export function finishExecution(run:Run, id:string, status:Detail["status"], data:Execution|null, terminal?:Trace) {
  const snapshot = run.pendingTurn?.threadStatus;
  const turn = (run.executions ??= []).push({id, status, startedAt:snapshot?.startedAt,
    finishedAt:snapshot?.finishedAt ?? terminal?.createdAt});
  applyExecution(run, turn, data, terminal);
  if (data?.model) run.effectiveModel = data.model;
}

export function restoreChatExecutions(run:ManualRun, events:ChatEvent[], details:{execution:Detail, usage?:Run["liveTurns"][number]}[] = []) {
  const cached = new Map(details.map(item => [item.execution.id, item]));
  const terminals = new Map<string, Detail>();
  for (const {executionId:id, type, createdAt} of events) {
    const status = terminalEvents.get(type);
    if (id && status) terminals.set(id, {id, status, finishedAt:createdAt, incomplete:true});
  }
  run.pendingDetails = [];
  run.executions = [];
  for (const detail of terminals.values()) {
    const entry = cached.get(detail.id);
    const turn = run.executions.push(entry?.execution ?? detail);
    if (!entry) run.pendingDetails.push(turn);
    if (entry?.usage) addUsage(run, {...entry.usage, turn});
  }
}

export async function loadExecutionDetails(api:PanelApi, run:ManualRun, count:1|20, signal:AbortSignal) {
  if (!run.pendingDetails?.length || !run.executions) return;
  const {executions} = run;
  signal = AbortSignal.any([signal, AbortSignal.timeout(45_000)]);
  const turns = run.pendingDetails.slice(-count).reverse();
  for (let offset = 0; offset < turns.length && !signal.aborted; offset += 4) {
    await Promise.all(turns.slice(offset, offset + 4).map(async turn => {
      const detail = executions[turn - 1];
      if (!detail?.incomplete) return;
      const data = await api.execution("chats/" + run.chatId + "/executions/" + detail.id, signal).catch(() => null);
      if (data && !signal.aborted) applyExecution(run, turn, data);
    }));
  }
  run.pendingDetails = run.pendingDetails.filter(turn => executions[turn - 1]?.incomplete);
}
