"use strict";

const archivePrefix = "souz.review.v1." + demoActor + ".run.";
const activeKey = "souz.review.v1." + demoActor + ".active";
const archiveEntries = new Map();
const historyView = document.querySelector("#view-history");
const historyItems = document.querySelector("#history-items");
const historyPagination = document.querySelector("#history-pagination");
const historyPages = document.querySelector("#history-pages");
const historyPageSize = 12;
const historyOutcomes = {
  pass:"Passed", fail:"Not passed", ungraded:"Ungraded",
  cancelled:"Stopped", failed:"Execution failed",
};
let historyPage = 1;

function isTerminal(run) {
  return ["completed", "cancelled", "failed"].includes(run?.state);
}

function validSnapshot(run) {
  if (run && !Object.hasOwn(scenarios, run.key) && validCopy(run.key, run.scenarioCopy))
    installCopy(run.key, run.scenarioCopy);
  return run && Object.hasOwn(scenarios, run.key) && typeof run.id === "string" &&
    Number.isFinite(run.started) && Number.isFinite(run.elapsed) &&
    Array.isArray(run.messages) && Array.isArray(run.calls) && Array.isArray(run.events);
}

function saveArchive(run) {
  archiveEntries.set(run.id, run);
  try {
    localStorage.setItem(archivePrefix + run.id, JSON.stringify(run));
  } catch {
    document.querySelector("#storage-note").hidden = false;
  }
}

function readArchive() {
  if (reviewPreview) return previewRuns();
  try {
    for (const key of Object.keys(localStorage)) {
      if (!key.startsWith(archivePrefix)) continue;
      let run;
      try {
        run = JSON.parse(localStorage.getItem(key));
      } catch {
        continue;
      }
      if (validSnapshot(run) && isTerminal(run) && key === archivePrefix + run.id)
        archiveEntries.set(run.id, run);
    }
  } catch {
    document.querySelector("#storage-note").hidden = false;
  }
  return [...archiveEntries.values()].sort((a, b) => b.started - a.started);
}

function findArchivedRun(id) {
  return reviewPreview ? previewRuns().find((run) => run.id === id) : archiveEntries.get(id);
}

function rememberActive(runs, selectedKey) {
  const activeRuns = [...runs.values()].filter((run) => !isTerminal(run));
  try {
    if (activeRuns.length)
      sessionStorage.setItem(activeKey, JSON.stringify({ selectedKey, activeRuns }));
    else sessionStorage.removeItem(activeKey);
  } catch {
    // The current page can still finish and archive its runs.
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
        ["running", "waiting", "delivery"].includes(run.state) &&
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

function renderHistory() {
  const runs = readArchive();
  const pageCount = Math.max(1, Math.ceil(runs.length / historyPageSize));
  historyPage = Math.min(historyPage, pageCount);
  document.querySelector("#history-empty").hidden = runs.length > 0;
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
    const name = document.createElement("strong");
    name.className = "history-name";
    const title = document.createElement("span");
    title.className = "history-title";
    const shortened = run.key === "sequence" && run.parts?.length > 3;
    title.textContent = shortened ? run.parts.slice(0, 2).map(partName).join(" → ") : runName(run);
    name.append(title);
    if (shortened) {
      const more = document.createElement("span");
      more.className = "history-more";
      more.textContent = "… +" + (run.parts.length - 2);
      name.append(more);
    }

    const status = document.createElement("small");
    const verdict = run.graded && ["pass", "fail"].includes(run.verdict) ? run.verdict : "ungraded";
    const outcome = run.state === "completed" ? verdict : run.state;
    status.dataset.outcome = outcome;
    status.textContent = t(historyOutcomes[outcome]);
    const stamp = document.createElement("time");
    stamp.dateTime = date.toISOString();
    stamp.textContent = date.toLocaleTimeString(locale(), { timeStyle:"medium" });
    button.append(name, status, stamp);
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

window.addEventListener("storage", (e) => {
  if (!historyView.hidden && e.key?.startsWith(archivePrefix)) renderHistory();
});
