import { type Summary } from "./runs.ts";
import { t, locale, modelLabel, duration } from "./locale.ts";

const escapeHtml = (value:unknown) =>
  String(value).replace(
    /[&<>"']/g,
    (ch) =>
      ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[
        ch
      ]!,
  );
export const numberText = (n?:number|null) =>
  n != null && Number.isFinite(n)
    ? n.toLocaleString(locale(), { maximumFractionDigits: 0 })
    : "—";
export function miniTable(headers:string[], rows:string[][]) {
  const cells = (values:string[], tag:string) =>
    values
      .map((v) => "<" + tag + ">" + escapeHtml(v) + "</" + tag + ">")
      .join("");
  return (
    '<div class="table-wrap"><table class="metrics-table"><thead><tr>' +
    cells(headers.map(t), "th") +
    "</tr></thead><tbody>" +
    rows.map((r) => "<tr>" + cells(r, "td") + "</tr>").join("") +
    "</tbody></table></div>"
  );
}

function mean(values:number[]) {
  return values.length
    ? values.reduce((a, b) => a + b, 0) / values.length
    : null;
}
function median(values:number[]) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b),
    middle = Math.floor(sorted.length / 2);
  return sorted.length % 2
    ? sorted[middle]
    : (sorted[middle - 1] + sorted[middle]) / 2;
}
const statsColumns = [
  ["model", "Model"],
  ["runs", "Runs"],
  ["scenarios", "Scenarios"],
  ["rate", "Success"],
  ["elapsed", "Median run"],
  ["tokens", "Avg tokens / run"],
] as const;
type SortKey = typeof statsColumns[number][0];
export function changeSort(field:string) {
  const column = statsColumns.find(([name]) => name === field);
  if (!column) return;
  descending = statsSort === field ? !descending : !["model", "elapsed"].includes(field);
  statsSort = column[0];
}
let statsSort:SortKey = "rate", descending = true;
export function aggregateRuns(runs:Summary[]) {
  const groups = new Map<string,Summary[]>();
  for (const r of runs) {
    const name = r.effectiveModel || "Unreported";
    if (!groups.has(name)) groups.set(name, []);
    groups.get(name)!.push(r);
  }
  return [...groups].map(([model, items]) => {
    const judged = items.filter((r) => r.graded),
      wins = judged.filter((r) => r.verdict === "pass").length;
    const finished = items.filter((run) => run.state === "completed");
    const tokens = finished.map((run) => run.liveTokenTotal).filter(n => n !== undefined);
    return {
      model,
      runs: items.length,
      scenarios: new Set(items.map((r) => r.key)).size,
      wins,
      graded: judged.length,
      rate: judged.length ? wins / judged.length : null,
      elapsed: median(finished.map((r) => r.elapsed).filter(Number.isFinite)),
      tokens: mean(tokens),
      tokenCoverage: tokens.length,
      completed: finished.length,
    };
  });
}
type Group = ReturnType<typeof aggregateRuns>[number];
export function sortModels(a:Group, b:Group) {
  if (statsSort === "model") {
    const byLabel = modelLabel(a.model).localeCompare(modelLabel(b.model));
    return (byLabel || a.model.localeCompare(b.model)) * (descending ? -1 : 1);
  }
  const av = a[statsSort],
    bv = b[statsSort];
  if (av == null || bv == null)
    return av == null && bv == null
      ? a.model.localeCompare(b.model)
      : av == null
        ? 1
        : -1;
  const diff = av - bv;
  return diff * (descending ? -1 : 1) || a.model.localeCompare(b.model);
}
export function renderStatsTable(groups:Group[], head:HTMLElement, body:HTMLElement) {
  head.innerHTML =
    "<tr>" +
    statsColumns
      .map(
        ([field, title]) =>
          '<th scope="col" aria-sort="' +
          (statsSort !== field
            ? "none"
            : descending
              ? "descending"
              : "ascending") +
          '"><button data-sort="' +
          field +
          '">' +
          t(title) +
          (statsSort === field ? (descending ? " ▾" : " ▴") : "") +
          "</button></th>",
      )
      .join("") +
    "</tr>";
  body.innerHTML =
    groups
      .map((g) => {
        const pct =
          g.rate == null
            ? "—"
            : g.rate.toLocaleString(locale(), {
                style: "percent",
                minimumFractionDigits: 1,
                maximumFractionDigits: 1,
              });
        const label = escapeHtml(modelLabel(g.model));
        const cells = [
          label,
          g.runs,
          g.scenarios,
          "<strong>" + pct + "</strong>" +
            (g.graded ? '<small title="' + escapeHtml(t("Passed / graded runs")) + '">' +
              g.wins + " / " + g.graded + "</small>" : ""),
          g.elapsed == null ? "—" : duration(g.elapsed),
          numberText(g.tokens) +
            (g.tokenCoverage > 0 && g.tokenCoverage < g.completed
              ? "<small>" +
                g.tokenCoverage +
                " / " +
                g.completed +
                " " +
                t("logged") +
                "</small>"
              : ""),
        ];
        return (
          "<tr>" + cells.map((c) => "<td>" + c + "</td>").join("") + "</tr>"
        );
      })
      .join("") ||
    '<tr><td colspan="' + statsColumns.length + '">' + t("No runs match these filters.") + "</td></tr>";
}
