"use strict";

const archivePrefix = "souz.review.v1." + demoActor + ".run.";
const activeKey = "souz.review.v1." + demoActor + ".active";
const archiveEntries = new Map();
const historyView = document.querySelector("#view-history");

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
  document.querySelector("#history-empty").hidden = runs.length > 0;
  document.querySelector("#history-items").replaceChildren(...runs.map((run) => {
    const button = document.createElement("button");
    button.type = "button";
    button.dataset.id = run.id;
    const name = document.createElement("strong");
    name.textContent = runName(run);
    const status = document.createElement("small");
    status.textContent = t(run.state === "cancelled" ? "Stopped" :
      run.state === "failed" ? "Execution failed" : "Run completed");
    const stamp = document.createElement("time");
    stamp.dateTime = new Date(run.started).toISOString();
    stamp.textContent = runStamp(run);
    button.append(name, status, stamp);
    return button;
  }));
}

window.addEventListener("storage", (e) => {
  if (!historyView.hidden && e.key?.startsWith(archivePrefix)) renderHistory();
});
