import type { ManualRun } from "../public/src/runs.ts";

export const createdAt = new Date().toISOString();
export function running():ManualRun {
  return {manual:true, owner:"tester", model:"demo", id:crypto.randomUUID(), chatId:crypto.randomUUID(),
    started:Date.now(), elapsed:0, state:"running", messages:[], liveTurns:[], events:[], results:[],
    pendingTurn:{content:"Hello", clientMessageId:crypto.randomUUID(), userSettings:null}};
}

export function message(seq:number) {
  return {seq, id:String(seq), role:"assistant", content:"Reply " + seq, createdAt};
}
