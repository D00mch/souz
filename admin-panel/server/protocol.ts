import { z } from "zod";
import { failure, settings, threadStatus } from "../shared/panel.ts";

export const souzBootstrap = z.object({
  settings, features:z.object({toolEvents:z.boolean(), streamingMessages:z.boolean()}),
  capabilities:z.object({
    tools:z.array(z.object({name:z.string()})),
    models:z.array(z.object({model:z.string(), serverManagedKey:z.boolean(), userManagedKey:z.boolean()})),
  }),
});
export const completion = z.object({
  error:z.object({code:z.unknown().optional(), message:z.string().optional()}).nullish(),
  choices:z.array(z.object({message:z.object({annotations:z.array(z.unknown()).optional()})})).optional(),
});

export type Command =
  | {kind:"chat.subscribe", requestId:string, afterSeq:number}
  | {kind:"thread.cancel", requestId:string, threadId:string}
  | {kind:"message.submit", requestId:string, payload:{
      device:{userId:string, deviceId:string, deviceType:"unknown", capabilities:string[]},
      content:{type:"text", source:"text", text:string},
      meta:{model:string, locale?:string, timeZone?:string},
    }};
export type ToolResult =
  | {status:"succeeded", result:object}
  | {status:"failed" | "timed_out", error:{code:string, message?:string}};

const ack = z.looseObject({
  kind:z.literal("ack"), chatId:z.string(), status:z.enum(["accepted","rejected"]),
  requestId:z.string().nullish(), threadId:z.string().nullish(), toolCallId:z.string().nullish(),
  duplicate:z.boolean().optional(), thread:z.object({id:z.string()}).nullish(), error:failure.nullish(),
});
export type Ack = z.infer<typeof ack>;
export const frameSchema = z.discriminatedUnion("kind", [
  ack,
  threadStatus.extend({kind:z.literal("status"), chatId:z.string(), type:z.literal("thread.status"),
    acceptsInput:z.boolean(), observedAt:z.string()}),
  z.object({kind:z.literal("event"), chatId:z.string(), seq:z.int().nullable(), type:z.string(),
    threadId:z.string().nullish(), createdAt:z.string(), payload:z.record(z.string(), z.unknown())}),
]);
export const toolCall = z.object({
  toolCallId:z.string().min(1), name:z.string(), deadlineAt:z.string().nullish(),
  arguments:z.record(z.string(), z.unknown()).optional(),
});
