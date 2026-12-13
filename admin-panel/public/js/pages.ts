import type { ChatEvent } from "../../shared/panel.ts";
import type { PanelApi } from "./api.ts";

async function pages<T extends {seq?:number|null}>(read:(query:URLSearchParams)=>Promise<{items:T[], clientEvents?:ChatEvent[]}>) {
  const items:T[] = [];
  let clientEvents:ChatEvent[] = [];
  let afterSeq = 0;
  for (;;) {
    const query = new URLSearchParams({limit:"100"});
    if (afterSeq) query.set("afterSeq", String(afterSeq));
    const page = await read(query);
    items.push(...page.items);
    clientEvents = page.clientEvents ?? clientEvents;
    if (page.items.length < 100) return {items, clientEvents};
    const next = page.items.at(-1)?.seq;
    if (next == null || next <= afterSeq) throw new Error("invalid_chat_history_cursor");
    afterSeq = next;
  }
}

export async function chatPages(api:PanelApi, id:string, signal:AbortSignal) {
  const path = "chats/" + id + "/";
  const [messages, events] = await Promise.all([
    pages(query => api.messages(path, query, signal)),
    pages(query => api.events(path, query, signal)).catch(() => ({items:[], clientEvents:[]})),
  ]);
  return {stored:messages.items, events:events.items, clientEvents:events.clientEvents};
}
