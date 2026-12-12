"use strict";

const statisticsView = document.querySelector("#view-statistics");
const scenarioFilter = document.querySelector("#analysis-scenario");
const periodFilter = document.querySelector("#analysis-period");
const analysisPeriods = {
  day:{days:1, label:"Last 24 hours"},
  week:{days:7, label:"Last 7 days"},
  month:{days:30, label:"Last 30 days"},
};
let lastObservedText;
let lastObservedLanguage;

function missingClientContext(entry) {
  if (!["tool.call.finished", "tool.call.failed"].includes(entry.backendType)) return false;
  const result = entry.data.resultPreview;
  return ["client_context_missing", "client_tool_unavailable"].includes(result?.error?.code) ||
    (entry.data.name === "orion.tools.list" && result?.tools?.length === 0);
}

function renderRunResult(run) {
  const expected = liveDemoScenarios[run.key]?.expected;
  const answers = run.results.map((result) => result.observed?.trim()).filter(Boolean);
  const observed = answers.length ? answers.join("\n\n") :
    run.messages.findLast((entry) => entry.who === "Souz" && !entry.intermediate && entry.at > 0)?.text.trim();
  document.querySelector("#review-expected").textContent = expected ? t(expected) : "—";

  const result = document.querySelector("#review-observed");
  const text = observed ?? "—";
  const markdownLanguage = observed != null ? language : null;
  if (text !== lastObservedText || markdownLanguage !== lastObservedLanguage) {
    result.classList.toggle("message-markdown", !!markdownLanguage);
    result.replaceChildren(markdownLanguage ? renderAssistantMarkdown(text) : text);
    lastObservedText = text;
    lastObservedLanguage = markdownLanguage;
  }
  document.querySelector("#review-expected-column").hidden = !!run.manual;
  document.querySelector("#review-observed-label").hidden = !!run.manual;
  result.classList.toggle("mismatch", run.verdict === "fail");

  const latestExecution = run.pendingTurn?.executionId ?? run.events.findLast((entry) =>
    ["execution.started", "thread.completed", "thread.failed", "thread.cancelled"].includes(entry.backendType)
  )?.executionId;
  const notice = document.querySelector("#run-tool-notice");
  notice.hidden = !latestExecution || !run.events.some((entry) =>
    entry.executionId === latestExecution && missingClientContext(entry));
  if (!notice.hidden) notice.textContent = t("A client tool for this action is unavailable.");
}

function analysisItems(runs) {
  const period = analysisPeriods[periodFilter.value];
  const since = period ? Date.now() - period.days * 86_400_000 : -Infinity;
  return runs.filter((run) => run.started >= since &&
    (scenarioFilter.value === "all" || run.key === scenarioFilter.value));
}

function fillFilter(select, entries, first) {
  const previous = select.value;
  select.replaceChildren(new Option(t(first), "all"), ...entries.map(([id, label]) => new Option(label, id)));
  select.value = entries.some(([id]) => id === previous) ? previous : "all";
  syncWorkspaceSelect(select);
}

function renderAnalysis() {
  fillFilter(scenarioFilter, availableScenarioKeys().map((key) => [key, reviewName(key)]), "All scenarios");
  fillFilter(periodFilter, Object.entries(analysisPeriods).map(([id, {label}]) => [id, t(label)]), "All time");
  renderStatsTable(aggregateRuns(analysisItems(readArchive())).sort(sortModels),
    document.querySelector("#analysis-head"), document.querySelector("#analysis-body"));
}

scenarioFilter.onchange = periodFilter.onchange = renderAnalysis;
document.querySelector("#analysis-head").onclick = (e) => {
  const field = e.target.closest("[data-sort]")?.dataset.sort;
  if (!field) return;
  descending = statsSort === field ? !descending : !["model", "elapsed"].includes(field);
  statsSort = field;
  renderAnalysis();
  document.querySelector('#analysis-head [data-sort="' + field + '"]').focus();
};
