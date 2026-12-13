import { storage } from "./context.ts";
import { element } from "./dom.ts";
import { scenarioKey, scenarios, type Run, type Summary, type Trace } from "./runs.ts";
import { resultPreview } from "./live-turn.ts";
import { syncWorkspaceSelect } from "./workspace-picker.ts";
import { t, language } from "./locale.ts";
import { renderAssistantMarkdown } from "./message-markdown.ts";
import { reviewName } from "./scenarios.ts";
import { aggregateRuns, renderStatsTable, changeSort, sortModels } from "./metrics.ts";

export const statisticsView = element("#view-statistics");
const scenarioFilter = element<HTMLSelectElement>("#analysis-scenario");
const periodFilter = element<HTMLSelectElement>("#analysis-period");
const analysisPeriods:Record<string,{days:number, label:string}> = {
  day:{days:1, label:"Last 24 hours"},
  week:{days:7, label:"Last 7 days"},
  month:{days:30, label:"Last 30 days"},
};
let lastObservedText:string;
let lastObservedLanguage:string|null;

export function missingClientContext(entry:Trace) {
  if (!["tool.call.finished", "tool.call.failed"].includes(entry.backendType ?? "")) return false;
  const result = resultPreview(entry.data.resultPreview);
  return ["client_context_missing", "client_tool_unavailable"].includes(result?.error?.code ?? "") ||
    (entry.data.name === "orion.tools.list" && result?.tools?.length === 0);
}

export function renderRunResult(run:Run) {
  const expected = run.manual ? undefined : scenarios[run.key].expected;
  const answers = run.results.map((result) => result.observed?.trim()).filter(Boolean);
  const observed = answers.length ? answers.join("\n\n") :
    run.messages.findLast((entry) => entry.who === "Souz" && !entry.intermediate && entry.at > 0)?.text.trim();
  element("#review-expected").textContent = expected ? t(expected) : "—";

  const result = element("#review-observed");
  const text = observed ?? "—";
  const markdownLanguage = observed != null ? language : null;
  if (text !== lastObservedText || markdownLanguage !== lastObservedLanguage) {
    result.classList.toggle("message-markdown", !!markdownLanguage);
    result.replaceChildren(markdownLanguage ? renderAssistantMarkdown(text) : text);
    lastObservedText = text;
    lastObservedLanguage = markdownLanguage;
  }
  element("#review-expected-column").hidden = !!run.manual;
  element("#review-observed-label").hidden = !!run.manual;
  result.classList.toggle("mismatch", !run.manual && run.verdict === "fail");

  const latestExecution = run.pendingTurn?.executionId ?? run.events.findLast((entry) =>
    ["execution.started", "thread.completed", "thread.failed", "thread.cancelled"].includes(entry.backendType ?? "")
  )?.executionId;
  const notice = element("#run-tool-notice");
  notice.hidden = !latestExecution || !run.events.some((entry) =>
    entry.executionId === latestExecution && missingClientContext(entry));
  if (!notice.hidden) notice.textContent = t("A client tool for this action is unavailable.");
}

function analysisItems(runs:Summary[]) {
  const period = analysisPeriods[periodFilter.value];
  const since = period ? Date.now() - period.days * 86_400_000 : -Infinity;
  return runs.filter((run) => run.started >= since &&
    (scenarioFilter.value === "all" || run.key === scenarioFilter.value));
}

function fillFilter(select:HTMLSelectElement, entries:[string,string][], first:string) {
  const previous = select.value;
  select.replaceChildren(new Option(t(first), "all"), ...entries.map(([id, label]) => new Option(label, id)));
  select.value = entries.some(([id]) => id === previous) ? previous : "all";
  syncWorkspaceSelect(select);
}

export function renderAnalysis() {
  fillFilter(scenarioFilter, scenarioKey.options.map((key) => [key, reviewName(key)]), "All scenarios");
  fillFilter(periodFilter, Object.entries(analysisPeriods).map(([id, {label}]) => [id, t(label)]), "All time");
  renderStatsTable(aggregateRuns(analysisItems(storage.readHistory(false).archive)).sort(sortModels),
    element("#analysis-head"), element("#analysis-body"));
}

scenarioFilter.onchange = periodFilter.onchange = renderAnalysis;
element("#analysis-head").onclick = (e) => {
  const field = (e.target instanceof Element ? e.target.closest<HTMLElement>("[data-sort]") : null)?.dataset.sort;
  if (!field) return;
  changeSort(field);
  renderAnalysis();
  element('#analysis-head [data-sort="' + field + '"]').focus();
};
