"use strict";

const statisticsView = document.querySelector("#view-statistics");
const scenarioFilter = document.querySelector("#analysis-scenario");
const batchFilter = document.querySelector("#analysis-batch");
let detailModel = null;
let inspectedCheck = null;
let lastObservedText;
let lastObservedLanguage;

function missingClientContext(entry) {
  if (entry.backendType !== "tool.call.finished") return false;
  const result = entry.data.resultPreview;
  return ["client_context_missing", "client_tool_unavailable"].includes(result?.error?.code) ||
    (entry.data.name === "orion.tools.list" && result?.tools?.length === 0);
}

function renderRunResult(run) {
  let expected;
  let observed;
  if (run.live) {
    if (run.key === "budget-report") expected = "16 699,20 ₽";
    const answers = run.results.map((result) => result.observed?.trim()).filter(Boolean);
    observed = answers.length ? answers.join("\n\n") : run.messages.findLast((entry) => entry.who === "Souz" && entry.at > 0)?.text.trim();
  } else if (run.parts?.length > 1) {
    const evidence = scenarioEvidence(run);
    expected = evidence.expected.length ? evidence.expected : null;
    observed = evidence.observed.length ? evidence.observed : null;
  } else if (run.parts) {
    expected = run.results[0]?.expected ?? run.expected;
    observed = run.results[0]?.observed;
  } else if (run.state === "completed") {
    ({expected, observed} = scenarioEvidence(run));
  } else {
    expected = run.expected ?? (run.answer || null);
    observed = run.actual;
  }
  document.querySelector("#review-expected").textContent = expected == null ? "—" : evidenceText(expected);
  const result = document.querySelector("#review-observed");
  const text = observed == null ? "—" : evidenceText(observed);
  const markdownLanguage = run.live && observed != null ? language : null;
  if (text !== lastObservedText || markdownLanguage !== lastObservedLanguage) {
    result.classList.toggle("message-markdown", !!markdownLanguage);
    result.replaceChildren(markdownLanguage ? renderAssistantMarkdown(text) : text);
    lastObservedText = text;
    lastObservedLanguage = markdownLanguage;
  }
  document.querySelector("#review-expected-column").hidden = !!run.manual;
  result.classList.toggle("mismatch", run.verdict === "fail");
  const notice = document.querySelector("#run-tool-notice");
  const latestExecution = run.live && (run.pendingTurn?.executionId ?? run.events.findLast((entry) =>
    ["execution.started", "thread.completed", "thread.failed", "thread.cancelled"].includes(entry.backendType)
  )?.executionId);
  const deviceMissing = latestExecution && run.events.some((entry) =>
    entry.executionId === latestExecution && missingClientContext(entry));
  notice.hidden = !deviceMissing;
  if (deviceMissing) notice.textContent = t(run.transport === "websocket"
    ? "The panel is connected. This run has no device tool for the requested action."
    : "A device tool was unavailable because this run has no connected device.");
  renderScenarioCheck(run);
}

function scenarioEvidence(run) {
  if (run.parts) {
    const collect = (field) => run.results.map((r, i) =>
      (i + 1) + ". " + partName(run.parts[i]) + " · " + evidenceText(r[field]));
    return {expected:collect("expected"), observed:collect("observed"),
      ok:run.results.length === run.parts.length && run.results.every((r) => r.ok)};
  }
  const base = fixtureBase(run.key);
  const spec = scenarios[base];
  const received = run.events.filter((e) => e.tool && e.data.tool === spec.tool && e.data.accepted);
  const receipts = received.map((e) => e.data[spec.field]);
  if (base === "doctor") {
    const eligible = physicians.filter((p) => p.price <= Number(run.answer)).map((p) => p.link);
    const consent = run.events.findIndex((e) => e.title === "Delivery requested" && e.data.confirmed);
    const expected = consent >= 0 ? eligible : [];
    const delivered = receipts.flat();
    const ok = received.length === (expected.length ? 1 : 0) &&
      received.every((e) => consent >= 0 && run.events.indexOf(e) > consent) &&
      JSON.stringify([...delivered].sort()) === JSON.stringify([...expected].sort());
    return { expected, observed: delivered, ok };
  }
  const expected = run.answer;
  const echoed = base !== "quick" || run.messages.at(-1)?.text.includes("«" + expected + "»");
  return { expected, observed: receipts, ok: receipts.length === 1 && receipts[0] === expected && echoed };
}
function evidenceText(value) {
  if (!Array.isArray(value)) return value;
  return value.length ? value.join("\n") : t("No deliveries");
}
function renderScenarioCheck(run) {
  const section = document.querySelector("#review-check");
  section.hidden = run?.state !== "completed" || run.live;
  inspectedCheck = section.hidden ? null : run;
  if (section.hidden) return;
  document.querySelector("#check-description").textContent = t(run.parts?.length === 1
    ? scenarios[run.parts[0].base].check : scenarios[run.key].check);
  document.querySelector("#grade-attempt").hidden = !!run.graded;
  const output = document.querySelector("#check-evidence");
  output.textContent = run.graded ? t(run.verdict === "pass" ? "✓ Passed" : "× Failed") : "";
}
function checkAttempt(run) {
  if (!run || run.live || run.state !== "completed" || run.graded) return;
  run.verdict = scenarioEvidence(run).ok ? "pass" : "fail";
  run.graded = true;
  for (const other of [openedRecord, reviewRuns.get(run.key)]) {
    if (other?.id === run.id) Object.assign(other, { graded: true, verdict: run.verdict });
  }
  saveArchive(run);
}
document.querySelector("#grade-attempt").onclick = () => {
  checkAttempt(inspectedCheck);
  if (inspectedCheck) renderRunResult(inspectedCheck);
};

function analysisItems(runs) {
  return runs.filter((r) => (scenarioFilter.value === "all" || r.key === scenarioFilter.value) &&
    (batchFilter.value === "all" || r.batchId === batchFilter.value));
}
function fillFilter(select, entries, first) {
  const previous = select.value;
  select.replaceChildren(new Option(t(first), "all"), ...entries.map(([id, label]) => new Option(label, id)));
  select.value = entries.some(([id]) => id === previous) ? previous : "all";
}
function renderAnalysis() {
  const runs = readArchive();
  fillFilter(scenarioFilter, Object.keys(scenarios).filter((key) => key !== "doctor" || runs.some((r) => r.key === key)).map((key) => [key, reviewName(key)]), "All scenarios");
  const batches = new Map();
  for (const r of runs) {
    if (r.batchId && (scenarioFilter.value === "all" || r.key === scenarioFilter.value))
      batches.set(r.batchId, runStamp({ id: r.batchId, started: r.batchAt }));
  }
  fillFilter(batchFilter, [...batches], "All time");
  const items = analysisItems(runs);
  const groups = aggregateRuns(items).sort(sortModels);
  renderStatsTable(groups, document.querySelector("#analysis-head"), document.querySelector("#analysis-body"));
  const batchGrader = document.querySelector("#grade-batch");
  batchGrader.hidden = batchFilter.value === "all";
  batchGrader.disabled = !items.some((r) => r.state === "completed" && !r.graded);
  const detail = document.querySelector("#analysis-runs");
  detail.replaceChildren();
  const group = groups.find((g) => g.model === detailModel);
  if (!group) return;
  const heading = document.createElement("h3");
  heading.textContent = t("Run history") + " · " + modelLabel(group.model);
  detail.append(heading);
  for (const run of group.items) {
    const button = document.createElement("button");
    button.type = "button";
    button.dataset.id = run.id;
    const result = run.state === "cancelled" ? "Stopped" : !run.graded ? "Ungraded" :
      run.verdict === "pass" ? "✓ Passed" : "× Failed";
    button.textContent = runName(run) + " · " + runStamp(run) + " · " + t(result);
    detail.append(button);
  }
}
function runComparison() {
  const batchId = crypto.randomUUID();
  const batchAt = Date.now();
  const keys = scenarioFilter.value === "all" ? Object.keys(scenarios).filter((k) => k !== "doctor") : [scenarioFilter.value];
  for (const key of keys) {
    const scenario = scenarios[key];
    for (const model of modelNames) {
      const run = createFixtureRun(key, {
        id: crypto.randomUUID(), model, batchId, batchAt, scenarioCopy: snapshotCopy(key),
        outcome: definitions[fixtureBase(key)] ? recordedOutcome(fixtureBase(key), scenario.initial, model) : "pass",
        autoReply: true, inputText: scenario.prompt, scriptedReply: scenario.initial,
        environment: { bundle: settings.bundle, mcp: settings.mcp },
      });
      initializeCalls(run);
      prepareFlow(run);
      startPanelRun(run);
      while (!isTerminal(run)) {
        const before = run.calls.length;
        stepPanel(run);
        // Fast-forward with the fixture clock, including a device/turn delay.
        run.elapsed += 120 + (run.calls.length > before ? run.calls.at(-1).durationMs : 0);
      }
      saveArchive(run);
    }
  }
  renderAnalysis();
  batchFilter.value = batchId;
  detailModel = null;
  renderAnalysis();
}
document.querySelector("#compare-models").onclick = runComparison;
document.querySelector("#grade-batch").onclick = () => {
  for (const run of analysisItems(readArchive())) checkAttempt(run);
  renderAnalysis();
  renderLaunch();
};
scenarioFilter.onchange = batchFilter.onchange = () => {
  detailModel = null;
  renderAnalysis();
};
document.querySelector("#analysis-head").onclick = (e) => {
  const field = e.target.closest("[data-sort]")?.dataset.sort;
  if (!field) return;
  descending = statsSort === field ? !descending : !["model", "latency", "elapsed", "cost"].includes(field);
  statsSort = field;
  renderAnalysis();
  document.querySelector('#analysis-head [data-sort="' + field + '"]').focus();
};
document.querySelector("#analysis-body").onclick = (e) => {
  const model = e.target.closest("[data-model]")?.dataset.model;
  if (!model) return;
  detailModel = detailModel === model ? null : model;
  renderAnalysis();
  if (detailModel) document.querySelector("#analysis-runs button")?.focus();
};
document.querySelector("#analysis-runs").onclick = (e) => {
  const run = archiveEntries.get(e.target.closest("button")?.dataset.id);
  if (!run) return;
  openArchivedRun(run);
};
for (const button of document.querySelectorAll("[data-dismiss]"))
  button.onclick = () => button.closest("dialog").close();
window.addEventListener("storage", (e) => {
  if (!e.key?.startsWith(archivePrefix)) return;
  const updated = readArchive().find((r) => archivePrefix + r.id === e.key);
  if (updated?.graded) {
    for (const run of [openedRecord, reviewRuns.get(updated.key)]) {
      if (run?.id === updated.id) Object.assign(run, { graded: true, verdict: updated.verdict });
    }
    renderLaunch();
  }
  if (!statisticsView.hidden) renderAnalysis();
});

const guideKey = "souz.review.v1." + demoActor + ".tour";
const reviewGuide = setupTour([
  ["#scenario-trigger", "Choose a scenario", "Open the list and choose a scenario to see the conversation before the first model call."],
  ["#run-reply", "Run a conversation", liveOwner
    ? "Run a scenario on the selected model. Reply yourself or turn on scripted replies."
    : "Start the demo and reply in Russian, or enable scripted replies. The run records the conversation and each model call."],
  ["#create-copy", "Make a personal copy", "Choose a template, name your scenario and edit the first message and scripted reply."],
  ...(liveOwner ? [["#open-chat", "Chat", "Use Chat to choose a model, send your own message and inspect the response and usage."]] : []),
  ["#open-history", "Reopen a run", "History keeps completed and stopped runs. Open one to inspect its messages, measurements and settings."],
  ["#open-models", "Compare models", liveOwner
    ? "Statistics compares recorded scenario runs by model. Filter by scenario to compare the same task."
    : "Compare the same scenarios across three demo models. Check the results when you want a success rate."],
], () => {
  navigateReview("scenarios");
  if (compactDrawer.matches) setSectionDrawer(false);
  if (selected.dataset.scenario === "sequence") selectOption(lastSimple);
  closeList();
}, () => remember("localStorage", guideKey, "seen"));
document.addEventListener("DOMContentLoaded", () => {
  if (!liveOwner && reviewSection === "scenarios" && !preference("localStorage", guideKey)) reviewGuide.startTour();
});
