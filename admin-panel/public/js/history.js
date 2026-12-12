"use strict";

const archivePrefix = reviewStoragePrefix + "run.";
const chatArchivePrefix = reviewStoragePrefix + "chat.";
const chatInspectionPrefix = "souz.panel." + liveOwner + ".chat.inspection.";
const historyClearedKey = reviewStoragePrefix + "historyCleared";
const activeKey = reviewStoragePrefix + "active";
const unsavedRuns = new Map();
const fallbackLimit = 12;

function keepInMemory(entries, id, entry) {
  entries.set(id, entry);
  if (entries.size > fallbackLimit) entries.delete(entries.keys().next().value);
  document.querySelector("#storage-note").hidden = false;
}
const unstoredChats = new Map();
const historyView = document.querySelector("#view-history");
const historyItems = document.querySelector("#history-items");
const historyStatus = document.querySelector("#history-status");
const historyPagination = document.querySelector("#history-pagination");
const historyPages = document.querySelector("#history-pages");
const clearHistoryButton = document.querySelector("#clear-history");
const historySize = document.querySelector("#history-size");
const historyPageSize = 12;
const historyOutcomes = {
  pass:"Passed", fail:"Not passed", ungraded:"Ungraded",
  cancelled:"Stopped", failed:"Execution failed",
};
let historyPage = 1;
let historyRefreshPending = false;

function isTerminal(run) {
  return ["completed", "cancelled", "failed"].includes(run?.state);
}

function validSnapshot(run) {
  return run && Object.hasOwn(liveDemoScenarios, run.key) && typeof run.id === "string" &&
    Number.isFinite(run.started) && Number.isFinite(run.elapsed) &&
    Array.isArray(run.messages) && Array.isArray(run.events) && Array.isArray(run.results) &&
    Array.isArray(run.liveTurns) && Array.isArray(run.parts?.[0]?.turns) && Array.isArray(run.inputs?.[0]);
}

function saveArchive(run) {
  try {
    localStorage.setItem(archivePrefix + run.id, JSON.stringify(run));
    unsavedRuns.delete(run.id);
  } catch {
    keepInMemory(unsavedRuns, run.id, run);
  }
}

function* storedHistoryEntries(matches) {
  try {
    for (const key of Object.keys(localStorage)) {
      if (!matches(key)) continue;
      const value = localStorage.getItem(key);
      if (value !== null) yield [key, value];
    }
  } catch {
    document.querySelector("#storage-note").hidden = false;
  }
}

function readArchive(entries) {
  const summaries = [...unsavedRuns.values()];
  for (const [key, value] of entries ?? storedHistoryEntries((key) => key.startsWith(archivePrefix))) {
    if (!key.startsWith(archivePrefix)) continue;
    const run = findArchivedRun(key.slice(archivePrefix.length), value);
    if (run) {
      const {id, started, key:scenario, state, elapsed, effectiveModel, graded, verdict, liveTokenTotal} = run;
      summaries.push({id, started, key:scenario, state, elapsed, effectiveModel, graded, verdict, liveTokenTotal});
    }
  }
  return summaries.sort((a, b) => b.started - a.started);
}

function findArchivedRun(id, value = preference("localStorage", archivePrefix + id)) {
  try {
    const run = JSON.parse(value);
    if (validSnapshot(run) && isTerminal(run) && run.id === id) return run;
  } catch { /* Ignore incomplete history entries. */ }
  return unsavedRuns.get(id);
}

function saveChatReference(run) {
  if (!run?.chatId) return false;
  const entry = {manual:true, id:run.chatId, started:run.started, model:run.model, liveOptions:run.liveOptions,
    webSearch:run.webSearch};
  const key = chatArchivePrefix + entry.id;
  try {
    if (localStorage.getItem(key)) return false;
    localStorage.setItem(key, JSON.stringify(entry));
    unstoredChats.delete(entry.id);
  } catch {
    if (unstoredChats.has(entry.id)) return false;
    keepInMemory(unstoredChats, entry.id, entry);
  }
  return true;
}

function findArchivedChat(id, value = preference("localStorage", chatArchivePrefix + id)) {
  if (!/^[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}$/.test(id)) return;
  try {
    const entry = JSON.parse(value);
    if (entry?.manual === true && entry.id === id && Number.isFinite(entry.started) && typeof entry.model === "string")
      return entry;
  } catch { /* Ignore incomplete history entries. */ }
  return unstoredChats.get(id);
}

function readChatArchive(entries) {
  const chats = new Map(unstoredChats);
  for (const [key, value] of entries) {
    if (!key.startsWith(chatArchivePrefix)) continue;
    const id = key.slice(chatArchivePrefix.length);
    const chat = findArchivedChat(id, value);
    if (chat) chats.set(id, chat);
  }
  return [...chats.values()];
}

function storedHistoryKey(key) {
  return key.startsWith(archivePrefix) || key.startsWith(chatArchivePrefix) ||
    key.startsWith(chatInspectionPrefix);
}

function resetHistory() {
  unsavedRuns.clear();
  unstoredChats.clear();
  historyPage = 1;
  document.querySelector("#storage-note").hidden = true;
  resetReviewHistory();
}

function rememberActive(runs, selectedKey) {
  const activeRuns = [...runs.values()].filter((run) => !isTerminal(run));
  try {
    if (activeRuns.length)
      sessionStorage.setItem(activeKey, JSON.stringify({ selectedKey, activeRuns }));
    else sessionStorage.removeItem(activeKey);
  } catch {
    // Prevent resubmission of an older turn if the updated snapshot exceeds quota.
    try { sessionStorage.removeItem(activeKey); } catch { /* Storage is disabled. */ }
    document.querySelector("#storage-note").hidden = false;
  }
}

function restoreActive() {
  // A newly opened tab can inherit session storage from its opener. Only a
  // reload resumes a live run, so a copied tab cannot drive the same attempt.
  if (performance.getEntriesByType("navigation")[0]?.type !== "reload") {
    try { sessionStorage.removeItem(activeKey); } catch { /* Storage unavailable. */ }
    return;
  }
  try {
    const saved = JSON.parse(sessionStorage.getItem(activeKey));
    if (Array.isArray(saved?.activeRuns)) {
      saved.activeRuns = saved.activeRuns.filter((run) => validSnapshot(run) &&
        ["running", "waiting"].includes(run.state) &&
        !preference("localStorage", archivePrefix + run.id));
      return saved;
    }
  } catch { /* No restorable session. */ }
}

function runStamp(run) {
  const date = new Date(run.started).toLocaleString(locale(), {
    dateStyle: "short", timeStyle: "medium",
  });
  return date + " · " + run.id.slice(0, 8);
}

function formatHistorySize(bytes) {
  const units = [[1024 ** 2, "MiB"], [1024, "KiB"], [1, "B"]];
  const [divisor, label] = units.find(([size]) => bytes >= size) ?? units.at(-1);
  return (bytes / divisor).toLocaleString(locale(), {maximumFractionDigits:1}) + " " + t(label);
}

function renderHistory() {
  const stored = [];
  let bytes = 0;
  for (const [key, value] of storedHistoryEntries(storedHistoryKey)) {
    // Count UTF-16 code units without retaining raw inspection payloads.
    bytes += 2 * (key.length + value.length);
    if (!key.startsWith(chatInspectionPrefix)) stored.push([key, value]);
  }
  const archive = readArchive(stored);
  const runs = [...archive, ...readChatArchive(stored)].sort((a, b) => b.started - a.started);
  const pageCount = Math.max(1, Math.ceil(runs.length / historyPageSize));
  historyPage = Math.min(historyPage, pageCount);
  const empty = document.querySelector("#history-empty");
  empty.hidden = runs.length > 0;
  const hasHistory = runs.length > 0 || bytes > 0;
  clearHistoryButton.parentElement.hidden = !hasHistory;
  clearHistoryButton.disabled = !hasHistory;
  historySize.hidden = bytes === 0;
  historySize.textContent = "≈ " + formatHistorySize(bytes);
  const start = (historyPage - 1) * historyPageSize;
  const today = new Date();
  const yesterday = new Date(today);
  yesterday.setDate(yesterday.getDate() - 1);
  const items = [];
  let previousDay;
  for (const run of runs.slice(start, start + historyPageSize)) {
    const date = new Date(run.started);
    const day = date.toDateString();
    if (day !== previousDay) {
      const heading = document.createElement("h2");
      heading.className = "history-day";
      heading.tabIndex = -1;
      heading.textContent = day === today.toDateString() ? t("Today") :
        day === yesterday.toDateString() ? t("Yesterday") :
        date.toLocaleDateString(locale(), { year:"numeric", month:"2-digit", day:"2-digit" });
      items.push(heading);
      previousDay = day;
    }

    const button = document.createElement("button");
    button.type = "button";
    button.dataset.id = run.id;
    if (run.manual) button.dataset.chat = "";
    const title = document.createElement("strong");
    title.className = "history-title";
    title.textContent = run.manual ? t("Chat") + " - " + run.id : runName(run);
    if (run.manual) title.title = title.textContent;
    button.append(title);
    if (!run.manual) {
      const status = document.createElement("small");
      const verdict = run.graded && ["pass", "fail"].includes(run.verdict) ? run.verdict : "ungraded";
      const outcome = run.state === "completed" ? verdict : run.state;
      status.dataset.outcome = outcome;
      status.textContent = t(historyOutcomes[outcome]);
      button.append(status);
    }
    const stamp = document.createElement("time");
    stamp.dateTime = date.toISOString();
    stamp.textContent = date.toLocaleTimeString(locale(), { timeStyle:"medium" });
    button.append(stamp);
    items.push(button);
  }
  historyItems.replaceChildren(...items);

  historyPagination.hidden = pageCount === 1;
  document.querySelector("#history-previous").disabled = historyPage === 1;
  document.querySelector("#history-next").disabled = historyPage === pageCount;
  const pageLinks = Math.min(pageCount, 5);
  const firstPage = Math.max(1, Math.min(historyPage - Math.floor(pageLinks / 2), pageCount - pageLinks + 1));
  historyPages.replaceChildren(...Array.from({ length:pageLinks }, (_, index) => {
    const page = firstPage + index;
    const button = document.createElement("button");
    button.type = "button";
    button.dataset.page = page;
    button.textContent = page;
    button.setAttribute("aria-label", t("Page") + " " + page);
    if (page === historyPage) button.setAttribute("aria-current", "page");
    return button;
  }));
}

historyPagination.onclick = (event) => {
  const button = event.target.closest("button");
  if (!button || button.disabled) return;
  const page = button.dataset.page ? Number(button.dataset.page) : historyPage + Number(button.dataset.step);
  if (page === historyPage) return;
  historyPage = page;
  renderHistory();
  historyItems.querySelector(".history-day")?.focus({ preventScroll:true });
  window.scrollTo(0, 0);
};

clearHistoryButton.onclick = () => {
  if (clearHistoryButton.disabled ||
      !confirm(t("Clear chat and run history for this user in this browser?"))) return;
  try {
    for (const key of Object.keys(localStorage).filter(storedHistoryKey)) localStorage.removeItem(key);
  } catch {
    historyStatus.textContent = t("Could not clear the history stored in this browser.");
    historyStatus.hidden = false;
    return;
  }
  remember("localStorage", historyClearedKey, String(Date.now()));
  resetHistory();
  sectionTitle.focus({preventScroll:true});
};

window.addEventListener("storage", (e) => {
  if (e.storageArea !== localStorage) return;
  if (e.key === null || (e.key === historyClearedKey && e.newValue !== null)) {
    resetHistory();
    return;
  }
  if (!storedHistoryKey(e.key) || historyRefreshPending) return;
  historyRefreshPending = true;
  requestAnimationFrame(() => {
    historyRefreshPending = false;
    if (!historyView.hidden) renderHistory();
    if (!statisticsView.hidden) renderAnalysis();
  });
});
