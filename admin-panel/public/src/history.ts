import { storage, remember } from "./context.ts";
import { element } from "./dom.ts";
import { type ScenarioRun } from "./runs.ts";
import { t, locale } from "./locale.ts";
import { runName } from "./scenarios.ts";
import { renderAnalysis, statisticsView } from "./analysis.ts";

const {storedHistoryKey, historyClearedKey} = storage;
export const historyView = element("#view-history");
const historyItems = element("#history-items");
export const historyStatus = element("#history-status");
const historyPagination = element("#history-pagination");
const historyPages = element("#history-pages");
const clearHistoryButton = element<HTMLButtonElement>("#clear-history");
const historySize = element("#history-size");
const historyPageSize = 12;
const historyOutcomes = {
  pass:"Passed", fail:"Not passed", ungraded:"Ungraded",
  cancelled:"Stopped", failed:"Execution failed",
};
let historyPage = 1;
let historyRefreshPending = false;

export function runStamp(run:ScenarioRun) {
  const date = new Date(run.started).toLocaleString(locale(), {
    dateStyle: "short", timeStyle: "medium",
  });
  return date + " · " + run.id.slice(0, 8);
}

function formatHistorySize(bytes:number) {
  const units:[number,string][] = [[1024 ** 2, "MiB"], [1024, "KiB"], [1, "B"]];
  const [divisor, label] = units.find(([size]) => bytes >= size) ?? units[2];
  return (bytes / divisor).toLocaleString(locale(), {maximumFractionDigits:1}) + " " + t(label);
}

export function renderHistory() {
  const {archive, chats, bytes} = storage.readHistory();
  const runs = [...archive, ...chats].sort((a, b) => b.started - a.started);
  const pageCount = Math.max(1, Math.ceil(runs.length / historyPageSize));
  historyPage = Math.min(historyPage, pageCount);
  const empty = element("#history-empty");
  empty.hidden = runs.length > 0;
  const hasHistory = runs.length > 0 || bytes > 0;
  clearHistoryButton.parentElement!.hidden = !hasHistory;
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
      const verdict = run.graded && run.verdict || "ungraded";
      const outcome = run.state === "failed" || run.state === "cancelled" ? run.state : verdict;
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
  element<HTMLButtonElement>("#history-previous").disabled = historyPage === 1;
  element<HTMLButtonElement>("#history-next").disabled = historyPage === pageCount;
  const pageLinks = Math.min(pageCount, 5);
  const firstPage = Math.max(1, Math.min(historyPage - Math.floor(pageLinks / 2), pageCount - pageLinks + 1));
  historyPages.replaceChildren(...Array.from({ length:pageLinks }, (_, index) => {
    const page = firstPage + index;
    const button = document.createElement("button");
    button.type = "button";
    button.dataset.page = String(page);
    button.textContent = String(page);
    button.setAttribute("aria-label", t("Page") + " " + page);
    if (page === historyPage) button.setAttribute("aria-current", "page");
    return button;
  }));
}

historyPagination.onclick = (event) => {
  const button = (event.target instanceof Element ? event.target.closest<HTMLButtonElement>("button") : null);
  if (!button || button.disabled) return;
  const page = button.dataset.page ? Number(button.dataset.page) : historyPage + Number(button.dataset.step);
  if (page === historyPage) return;
  historyPage = page;
  renderHistory();
  historyItems.querySelector<HTMLElement>(".history-day")?.focus({ preventScroll:true });
  window.scrollTo(0, 0);
};

export function setupHistory(resetReviewHistory:()=>void) {
  function resetHistory() {
    storage.clearFallback();
    historyPage = 1;
    element("#storage-note").hidden = true;
    resetReviewHistory();
  }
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
    element("#section-title").focus({preventScroll:true});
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
}
