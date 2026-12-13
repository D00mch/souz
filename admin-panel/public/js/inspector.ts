import { preference, remember, reviewStoragePrefix } from "./context.ts";
import { element } from "./dom.ts";
import { isTerminal, terminalEvents, threadStatusLabels, type Run, type Detail } from "./runs.ts";
import { displayRunSettings } from "./workspace.ts";
import { t, language, duration } from "./locale.ts";
import { missingClientContext, renderRunResult } from "./analysis.ts";
import { numberText, miniTable } from "./metrics.ts";

export const metrics = element("#review-metrics");
function executionDuration(execution:Detail) {
  return Date.parse(execution.finishedAt ?? "") - Date.parse(execution.startedAt ?? "");
}

function renderTrace(run:Run) {
  const container = element("#review-events");
  if (container.dataset.run !== run.id || container.dataset.lang !== language) {
    container.replaceChildren();
    container.dataset.run = run.id;
    container.dataset.lang = language;
  }
  const first = container.childElementCount;
  const version = [run.executions?.length, run.pendingDetails?.length].join("/");
  const timesChanged = container.dataset.executions !== version;
  if (first === run.events.length && !timesChanged) return;
  const executionTimes = new Map((run.executions ?? []).map((execution) => [execution.id, executionDuration(execution)]));
  container.dataset.executions = version;
  for (let index = first; index < run.events.length; index++) {
    const entry = run.events[index];
    const elapsed = terminalEvents.has(entry.backendType ?? "") ? executionTimes.get(entry.executionId ?? "") : entry.data.durationMs;
    const elapsedText = Number.isFinite(elapsed) ? duration(elapsed) : "";
    const details = document.createElement("details");
    const summary = document.createElement("summary");
    const time = document.createElement("time");
    time.textContent = elapsedText;
    time.hidden = !elapsedText;
    const caption = [t(missingClientContext(entry) ? "Client tool unavailable" : entry.title)];
    if (entry.backendType === "thread.status" && entry.data.status) caption.push(t(threadStatusLabels[entry.data.status] ?? entry.data.status));
    if (entry.backendType?.startsWith("tool.call.") && entry.data.name) caption.push(entry.data.name);
    if (entry.data.query) caption.push(entry.data.query);
    if (entry.executionId && terminalEvents.has(entry.backendType ?? "")) time.dataset.execution = entry.executionId;
    summary.append(caption.join(" · "), time);
    const payload = document.createElement("pre");
    payload.textContent = JSON.stringify(entry.data, null, 2);
    details.append(summary, payload);
    container.append(details);
  }
  if (!first || !timesChanged) return;
  for (const time of container.querySelectorAll<HTMLElement>("time[data-execution]")) {
    const elapsed = executionTimes.get(time.dataset.execution ?? "");
    if (!Number.isFinite(elapsed)) continue;
    time.textContent = duration(elapsed);
    time.hidden = false;
  }
}

const inspectorTabs = [...document.querySelectorAll<HTMLButtonElement>("#review-inspector .tabs button")];
const inspectorTabKey = reviewStoragePrefix + "inspectorTab";
const savedInspectorTab = preference("sessionStorage", inspectorTabKey);
let activeInspectorTab = inspectorTabs.find((tab) => tab.getAttribute("aria-controls") === savedInspectorTab) ?? inspectorTabs[0];
export let inspectedRun:Run|undefined;
export const detailButton = element<HTMLButtonElement>("#load-usage");

for (const tab of inspectorTabs) {
  tab.onclick = () => {
    activeInspectorTab = tab;
    remember("sessionStorage", inspectorTabKey, tab.getAttribute("aria-controls")!);
    renderRunInspector(inspectedRun);
  };
}

export function renderRunInspector(run?:Run|null) {
  inspectedRun = run ?? undefined;
  const reference = element("#run-reference");
  reference.hidden = !run || !!run.manual;
  if (run && !reference.hidden) reference.textContent = run.id.slice(0, 8);
  const empty = element("#run-details-empty");
  empty.hidden = !!run;
  empty.textContent = t(!element("#view-chat").hidden
    ? "Send a message to see its execution details here."
    : "Run the scenario to see its details here.");
  for (const tab of inspectorTabs) {
    const active = tab === activeInspectorTab;
    tab.setAttribute("aria-pressed", String(active));
    document.getElementById(tab.getAttribute("aria-controls")!)!.hidden = !run || !active;
  }
  if (!run) return;
  switch (activeInspectorTab.getAttribute("aria-controls")) {
    case "review-result": renderRunResult(run); break;
    case "review-metrics": renderRunMetrics(run); break;
    case "execution-events": renderTrace(run); break;
    case "run-config": displayRunSettings(run); break;
  }
}

function renderRunMetrics(run:Run) {
  const usageVersion = [run.id, run.state, run.liveTurns?.length, run.executions?.length, run.pendingDetails?.length, language].join("/");
  if (metrics.dataset.version === usageVersion) return;
  metrics.dataset.version = usageVersion;
  const executionTimes = (run.executions ?? []).map(executionDuration);
  const hasExecutionTime = executionTimes.length > 0 && executionTimes.every(Number.isFinite);
  element("#review-execution-time-row").hidden = !hasExecutionTime;
  if (hasExecutionTime)
    element("#review-execution-time").textContent = duration(executionTimes.reduce((sum, time) => sum + time, 0));
  const callList = element("#review-call-list");
  const previous = callList.querySelector<HTMLElement>(".table-wrap");
  const scrollLeft = metrics.dataset.run === run.id ? previous?.scrollLeft ?? 0 : 0;
  const keepFocus = !!previous && document.activeElement === previous;
  metrics.dataset.run = run.id;
  renderLiveUsage(run);
  const remaining = run.pendingDetails?.length;
  detailButton.hidden = !remaining;
  detailButton.disabled = !isTerminal(run);
  if (remaining) {
    detailButton.textContent = t("Load more usage") + " (" + remaining + ")";
    element("#review-tokens").textContent = "—";
  }
  const tableViewport = callList.querySelector<HTMLElement>(".table-wrap");
  if (tableViewport) {
    tableViewport.tabIndex = 0;
    tableViewport.setAttribute("role", "region");
    tableViewport.setAttribute("aria-label", t("Usage by turn"));
    tableViewport.scrollLeft = scrollLeft;
    if (keepFocus) tableViewport.focus({preventScroll:true});
  }
}

function renderLiveUsage(run:Run) {
  element("#review-tokens").textContent = numberText(run.liveTokenTotal);
  const rows = new Map<number, {time?:number} & Partial<Run["liveTurns"][number]>>((run.executions ?? []).map((execution, index) => [index + 1, {
    time:executionDuration(execution),
  }]));
  for (const {turn, input, output, cached, total} of run.liveTurns)
    rows.set(turn, {...rows.get(turn), input, output, cached, total});
  element("#review-call-list").innerHTML = rows.size
    ? miniTable(["Turn","Execution time","Input","Output","Cached input","Total tokens"],
      [...rows].map(([turn, {time,input,output,cached,total}]) =>
        [numberText(turn), duration(time), ...[input,output,cached,total].map(numberText)]))
    : t("Usage has not been reported yet.");
}
