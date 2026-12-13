import { z } from "zod";
import { chatReference, completeTokenTotal, inspection, isTerminal, manualRun, scenarioKey, scenarioRun,
  type ChatReference, type ManualRun, type ScenarioKey, type ScenarioRun, type Summary } from "./runs.ts";

const session = z.object({run:manualRun.optional(), requestedModel:z.string()});
const active = z.object({selectedKey:scenarioKey, activeRuns:z.array(z.unknown())});
type Area = "sessionStorage" | "localStorage";
type Store = {getItem:(key:string)=>string|null, setItem:(key:string, value:string)=>void, removeItem:(key:string)=>void};

function summarize(run:ScenarioRun):Summary {
  const {id, started, key, state, elapsed, effectiveModel, graded, verdict} = run;
  return {id, started, key, state, elapsed, effectiveModel, graded, verdict, liveTokenTotal:completeTokenTotal(run)};
}

export function panelStorage(owner:string, area:(name:Area)=>Store, warn:()=>void) {
  const prefix = "souz.review.v1.live-" + owner + ".";
  const archivePrefix = prefix + "run.";
  const chatPrefix = prefix + "chat.";
  const historyClearedKey = prefix + "historyCleared";
  const manualKey = "souz.panel." + owner + ".chat";
  const inspectionPrefix = manualKey + ".inspection.";
  const activeKey = prefix + "active";
  const fallbackRuns = new Map<string,ScenarioRun>();
  const fallbackChats = new Map<string,ChatReference>();

  function preference(name:Area, key:string) {
    try { return area(name).getItem(key); } catch { return null; }
  }
  function remember(name:Area, key:string, value:string) {
    try { area(name).setItem(key, value); } catch { /* Optional preference. */ }
  }
  function saveSession(key:string, value?:object) {
    try {
      if (value) area("sessionStorage").setItem(key, JSON.stringify(value));
      else area("sessionStorage").removeItem(key);
    } catch {
      // Never replay a stale pending turn after a quota failure.
      try { area("sessionStorage").removeItem(key); } catch { /* Storage is disabled. */ }
      warn();
    }
  }
  function restoreManual(reload:boolean) {
    if (!reload) {
      saveSession(manualKey);
      remember("sessionStorage", manualKey + ".draft", "");
      return;
    }
    const saved = session.safeParse(parse(preference("sessionStorage", manualKey))).data;
    const run = saved?.run;
    return {run:run?.owner === owner ? run : undefined, requestedModel:saved?.requestedModel ?? "",
      draft:preference("sessionStorage", manualKey + ".draft") ?? ""};
  }
  function restoreActive(reload:boolean) {
    if (!reload) return saveSession(activeKey);
    const saved = active.safeParse(parse(preference("sessionStorage", activeKey))).data;
    if (!saved) return;
    const activeRuns = saved.activeRuns.map(item => scenarioRun.safeParse(item).data)
      .filter((run):run is ScenarioRun => !!run && run.owner === owner && !isTerminal(run) &&
        !preference("localStorage", archivePrefix + run.id));
    return {selectedKey:saved.selectedKey, activeRuns};
  }
  function rememberActive(runs:Map<ScenarioKey,ScenarioRun>, selectedKey:ScenarioKey) {
    const activeRuns = [...runs.values()].filter(run => !isTerminal(run));
    saveSession(activeKey, activeRuns.length ? {selectedKey, activeRuns} : undefined);
  }
  function storeEntry<T extends {id:string}>(key:string, entry:T, fallback:Map<string,T>) {
    try {
      area("localStorage").setItem(key, JSON.stringify(entry));
      fallback.delete(entry.id);
    } catch {
      fallback.set(entry.id, entry);
      if (fallback.size > 12) fallback.delete(fallback.keys().next().value!);
      warn();
    }
  }
  function saveChatReference(run:ManualRun) {
    if (!run.chatId || fallbackChats.has(run.chatId) || preference("localStorage", chatPrefix + run.chatId)) return false;
    const {chatId:id, started, model, liveOptions, webSearch} = run;
    const clearedAt = Number(preference("localStorage", historyClearedKey));
    if (started <= clearedAt) {
      const lastMessage = run.messages.findLast(message => message.who === "You");
      if (!lastMessage || started + lastMessage.at <= clearedAt) return false;
    }
    storeEntry(chatPrefix + id, {manual:true, id, started, model, liveOptions, webSearch}, fallbackChats);
    return true;
  }
  function findArchivedRun(id:string, value = preference("localStorage", archivePrefix + id)) {
    const run = scenarioRun.safeParse(parse(value)).data;
    return run && run.id === id && run.owner === owner && isTerminal(run) ? run : fallbackRuns.get(id);
  }
  function findArchivedChat(id:string, value = preference("localStorage", chatPrefix + id)) {
    const entry = chatReference.safeParse(parse(value)).data;
    return entry?.id === id ? entry : fallbackChats.get(id);
  }
  function storedHistoryKey(key:string) {
    return key.startsWith(archivePrefix) || key.startsWith(chatPrefix) || key.startsWith(inspectionPrefix);
  }
  function readHistory(includeChats = true) {
    const archive = [...fallbackRuns.values()].map(summarize);
    const chats = new Map(fallbackChats);
    let bytes = 0;
    try {
      for (const key of Object.keys(area("localStorage"))) {
        if (!(includeChats ? storedHistoryKey(key) : key.startsWith(archivePrefix))) continue;
        const value = preference("localStorage", key);
        if (!value) continue;
        bytes += 2 * (key.length + value.length);
        if (key.startsWith(archivePrefix)) {
          const run = findArchivedRun(key.slice(archivePrefix.length), value);
          if (run) archive.push(summarize(run));
        } else if (key.startsWith(chatPrefix)) {
          const chat = findArchivedChat(key.slice(chatPrefix.length), value);
          if (chat) chats.set(chat.id, chat);
        }
      }
    } catch { warn(); }
    return {archive, chats:[...chats.values()], bytes};
  }
  function saveInspection(run:ManualRun) {
    if (!run.chatId || !isTerminal(run) || !findArchivedChat(run.chatId)) return false;
    const liveEvents = run.events.filter(entry => entry.clientEventId);
    const usages = new Map(run.liveTurns.map(usage => [usage.turn, usage]));
    const details = (run.executions ?? []).map((execution, index) => ({execution, usage:usages.get(index+1)}))
      .filter(({execution}) => !execution.incomplete).slice(-500);
    try {
      area("localStorage").setItem(inspectionPrefix + run.chatId,
        JSON.stringify({liveEvents, latestUserSettings:run.latestUserSettings, details}));
      return true;
    } catch { warn(); return false; }
  }
  return {
    prefix, preference, remember, restoreManual, rememberActive, restoreActive,
    historyClearedKey, storedHistoryKey, readHistory, findArchivedChat, findArchivedRun,
    saveChatReference, saveInspection,
    saveArchive:(run:ScenarioRun) => storeEntry(archivePrefix + run.id, run, fallbackRuns),
    saveDraft:(draft:string) => remember("sessionStorage", manualKey + ".draft", draft),
    saveManual:(run:ManualRun|undefined, requestedModel:string) => saveSession(manualKey, {run, requestedModel}),
    readInspection:(id:string) => inspection.safeParse(parse(preference("localStorage", inspectionPrefix + id))).data ?? {},
    clearFallback() { fallbackRuns.clear(); fallbackChats.clear(); },
  };
}

function parse(value:string|null):unknown {
  try { return value && JSON.parse(value); } catch { return null; }
}
