import { z } from "zod";
import { eventPayload, inspectionSettings, options, threadStatus, uuid } from "../../shared/panel.ts";

export const scenarios = {
  "demo-trains-success": {name:"Test scenario — success", expected:"DEMO-202 · 14:20"},
  "demo-trains-error": {name:"Test scenario — error", expected:"The test ticket service is unavailable."},
};
export type ScenarioKey = keyof typeof scenarios;
export const scenarioKey = z.enum(Object.keys(scenarios) as ScenarioKey[]);
const terminalState = z.enum(["completed", "cancelled", "failed"]);
export const terminalEvents = new Map<string,z.infer<typeof terminalState>>([
  ["execution.finished","completed"], ["thread.completed","completed"],
  ["execution.failed","failed"], ["thread.failed","failed"],
  ["execution.cancelled","cancelled"], ["thread.cancelled","cancelled"],
]);
export const threadStatusLabels:Record<string,string> = {
  queued:"Queued", running:"Running", waiting_option:"Waiting for a reply", cancelling:"Stopping…",
  completed:"Completed", cancelled:"Run stopped", failed:"Execution failed", disconnected:"Runtime unavailable",
};

const pending = z.object({
  content:z.string(), clientMessageId:uuid, executionId:uuid.optional(), submitted:z.boolean().optional(),
  userSettings:inspectionSettings.nullish(), webSearch:z.boolean().optional(), threadStatus:threadStatus.nullish(),
  cancelSent:z.boolean().optional(), cancelRequestId:uuid.optional(), eventOffset:z.int().optional(),
  deadline:z.number().optional(), recoverUntil:z.number().optional(), pollStarted:z.number().optional(),
  nextStatusCheck:z.number().optional(), pollDelay:z.number().optional(), connectionRetries:z.int().optional(),
  messageCursor:z.int().optional(),
});
export type PendingTurn = z.infer<typeof pending>;
const usage = z.object({
  turn:z.int(), input:z.number().nullish(), output:z.number().nullish(), cached:z.number().nullish(), total:z.number(),
});
const detail = z.object({
  id:z.string(), status:z.enum([...terminalState.options, "disconnected"]), model:z.string().nullish(),
  provider:z.string().nullish(), startedAt:z.string().nullish(), finishedAt:z.string().nullish(), incomplete:z.boolean().optional(),
});
export type Detail = z.infer<typeof detail>;
const trace = z.object({
  at:z.number(), title:z.string(), data:eventPayload, backendType:z.string().optional(), createdAt:z.string().optional(),
  executionId:z.string().nullish(), clientEventId:z.string().optional(),
});
export type Trace = z.infer<typeof trace>;
export const inspection = z.object({
  liveEvents:z.array(trace).optional(), latestUserSettings:inspectionSettings.nullish(),
  details:z.array(z.object({execution:detail, usage:usage.optional()})).optional(),
});
export const chatReference = z.object({
  manual:z.literal(true), id:uuid, started:z.number(), model:z.string(), liveOptions:options.optional(), webSearch:z.boolean().optional(),
});
export type ChatReference = z.infer<typeof chatReference>;
const outcome = z.object({after:z.int(), state:terminalState, detail:z.string().optional()});
export type Outcome = z.infer<typeof outcome>;
const run = z.object({
  id:uuid, chatId:uuid.optional(), owner:z.string(), ownerLabel:z.string().optional(), started:z.number(), elapsed:z.number(),
  model:z.string(), effectiveModel:z.string().optional(), liveOptions:options.optional(), webSearch:z.boolean().optional(),
  state:z.enum(["waiting", "running", ...terminalState.options]), pendingTurn:pending.optional(),
  stopRequested:z.boolean().optional(), liveError:z.string().optional(), cursor:z.int().optional(),
  lastClientEventId:z.string().optional(), dialogueLocale:z.string().optional(),
  messages:z.array(z.object({who:z.string(), text:z.string(), at:z.number(), intermediate:z.boolean().optional()})),
  events:z.array(trace), results:z.array(z.object({observed:z.string()})), outcomes:z.array(outcome).optional(),
  liveTurns:z.array(usage), liveTokenTotal:z.number().optional(), executions:z.array(detail).optional(),
  pendingDetails:z.array(z.int().positive()).optional(),
});
export const manualRun = run.extend({
  manual:z.literal(true), latestUserSettings:inspectionSettings.nullish(),
  state:z.enum(["running", ...terminalState.options]),
}).refine(value => value.state !== "running" || !!value.pendingTurn);
const inputs = z.array(z.array(z.object({text:z.string()})));
export const scenarioRun = run.extend({
  manual:z.literal(false).optional(), key:scenarioKey, parts:z.array(z.object({turns:z.array(z.string()).min(1)})).min(1),
  inputs:inputs.min(1), playback:inputs.optional(), autoReply:z.boolean(),
  draft:z.string().optional(), graded:z.boolean().optional(), verdict:z.enum(["pass","fail"]).optional(),
}).refine(value => value.state !== "running" || !!value.pendingTurn);
export type ManualRun = z.infer<typeof manualRun>;
export type ScenarioRun = z.infer<typeof scenarioRun>;
export type Run = ManualRun | ScenarioRun;
export type Summary = Pick<ScenarioRun, "manual" | "id" | "started" | "key" | "state" | "elapsed" |
  "effectiveModel" | "graded" | "verdict" | "liveTokenTotal">;

export function isTerminal(run?:Run):run is Run & {state:Outcome["state"]} {
  return !!run && run.state !== "running" && run.state !== "waiting";
}

export function proposedTurn(run:ScenarioRun) {
  return run.parts[0].turns[run.inputs[0].length + 1];
}
export function nextRecordedInput(run:ScenarioRun) {
  return run.playback?.[0]?.[run.inputs[0].length];
}
