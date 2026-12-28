import { z } from "zod";

export const tester = z.object({id:z.string(), label:z.string()});
export type Tester = z.infer<typeof tester>;
const mcpServer = z.object({
  enabled:z.boolean(), description:z.string(), url:z.string().nullish(), authProfile:z.string().nullish(),
});
export const options = z.object({locale:z.string(), timeZone:z.string()});
export const settings = options.extend({
  defaultModel:z.string(), temperature:z.number(), systemPrompt:z.string().nullish(),
  enabledTools:z.array(z.string()), showToolEvents:z.boolean(), streamingMessages:z.boolean(),
  narrateSteps:z.boolean(), intermediateMessages:z.boolean(), interfaceLanguage:z.string(),
  requestTimeoutMillis:z.number(), useFewShotExamples:z.boolean(), mcp:z.record(z.string(), mcpServer),
});
export type Settings = z.infer<typeof settings>;
export const settingsPatch = settings.extend({
  defaultModel:z.string().max(128), systemPrompt:z.string().max(6000),
  locale:z.string().max(32), timeZone:z.string().max(80),
}).partial();
export const inspectionSettings = settings.pick({temperature:true, systemPrompt:true, enabledTools:true})
  .extend({mcp:z.array(z.object({name:z.string(), enabled:z.boolean()}))});
export const bootstrap = z.object({
  user:tester, settings, tools:z.array(z.string()),
  features:z.object({showToolEvents:z.boolean(), streamingMessages:z.boolean(), polzaWebSearch:z.boolean()}),
  models:z.array(z.object({model:z.string(), label:z.string().optional()})), unavailableModels:z.array(z.string()),
});
export type Bootstrap = z.infer<typeof bootstrap>;

export const connection = z.object({
  id:z.string().regex(/^[a-f0-9-]{36}$/), alias:z.string(), version:z.string(),
  modelId:z.string(), baseUrl:z.string(), disableThinking:z.boolean().default(false),
});
export const connectionState = z.object({
  enabled:z.boolean(), busy:z.boolean().optional(), pending:z.boolean().optional(), failed:z.boolean().optional(),
  loadedRevision:z.string().optional(), desiredRevision:z.string().optional(),
  items:z.array(connection.extend({pending:z.boolean(), pendingRemoval:z.boolean().optional()})),
});
export type ConnectionState = z.infer<typeof connectionState>;
export function activeStandModelLabels(items:z.infer<typeof connection>[]) {
  const labels = items.map(({modelId, baseUrl}) => modelId + " · " + new URL(baseUrl).host);
  return new Map(items.map(({alias}, index) => {
    const label = labels[index];
    return [alias, labels.indexOf(label) === labels.lastIndexOf(label) ? label : label + " · " + alias.slice(-8)];
  }));
}

export type ConnectionDraft = {baseUrl:string, modelId:string, apiKey:string, disableThinking:boolean, receipt?:string};
export const connectionResult = z.object({
  receipt:z.string().optional(), issue:z.string().optional(), verified:z.boolean().optional(), saved:z.boolean().optional(),
}).refine(value => value.issue || value.receipt || value.verified || value.saved);

export const uuidPattern = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
export const uuid = z.string().regex(uuidPattern);
export const createChat = z.object({
  requestId:uuid, title:z.string().max(160), demoTrains:z.boolean().optional(), webSearch:z.boolean().optional(),
});
export const submitMessage = z.object({
  content:z.string().max(3000).refine(text => text.trim().length > 0),
  model:z.string().max(128), clientMessageId:uuid, options:options.partial().optional(), webSearch:z.boolean().optional(),
});
export const cancellation = z.object({threadId:uuid, requestId:uuid});
export const failure = z.looseObject({code:z.string(), message:z.string().optional()});
export const threadStatus = z.looseObject({
  threadId:z.string(), alive:z.boolean(), error:failure.nullish(), startedAt:z.string().nullish(), finishedAt:z.string().nullish(),
  status:z.enum(["queued", "running", "waiting_option", "cancelling", "cancelled", "completed", "failed"]),
});
const usage = z.object({
  promptTokens:z.number().nullish(), completionTokens:z.number().nullish(),
  precachedTokens:z.number().nullish(), totalTokens:z.number().nullish(),
});
export const execution = z.looseObject({
  model:z.string().nullish(), provider:z.string().nullish(), startedAt:z.string().nullish(), finishedAt:z.string().nullish(),
  assistantMessageId:z.string().nullish(), errorCode:z.string().nullish(), errorMessage:z.string().nullish(),
  usage:usage.loose().nullish(),
});
export type Execution = z.infer<typeof execution>;
export const eventPayload = z.looseObject({
  ...usage.shape, name:z.string().nullish(), query:z.string().nullish(), durationMs:z.number().nullish(),
  status:z.string().nullish(), content:z.string().nullish(), response:z.string().nullish(),
  assistantMessageId:z.string().nullish(), errorCode:z.string().nullish(), message:z.string().nullish(),
  error:failure.nullish(),
});
const event = z.looseObject({
  seq:z.int().nullish(), type:z.string(), executionId:z.string().nullish(), clientEventId:z.string().optional(),
  createdAt:z.string(), payload:eventPayload,
});
export type ChatEvent = z.infer<typeof event>;
export const events = z.looseObject({
  items:z.array(event), clientEvents:z.array(event).optional(), threadStatus:threadStatus.optional(),
});
export const messages = z.looseObject({items:z.array(z.looseObject({
  seq:z.int(), id:z.string(), role:z.string(), content:z.string(), createdAt:z.string(),
}))});
export const panelError = z.object({error:z.string(), detail:z.string().optional()});
export function errorCode(error:unknown) {
  return error instanceof Error && "code" in error && typeof error.code === "string" ? error.code : undefined;
}
export function errorMessage(error:unknown) {
  return error instanceof Error ? error.message : String(error);
}
