"use strict";

const escapeHtml = (value) =>
  String(value).replace(
    /[&<>"']/g,
    (ch) =>
      ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[
        ch
      ],
  );
const numberText = (n) =>
  Number.isFinite(n)
    ? n.toLocaleString(locale(), { maximumFractionDigits: 0 })
    : "—";
function miniTable(headers, rows) {
  const cells = (values, tag) =>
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

function mean(values) {
  return values.length
    ? values.reduce((a, b) => a + b, 0) / values.length
    : null;
}
function median(values) {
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
];
let statsSort = "rate", descending = true;
function aggregateRuns(runs) {
  const groups = new Map();
  for (const r of runs) {
    const name = r.effectiveModel || "Unreported";
    if (!groups.has(name)) groups.set(name, []);
    groups.get(name).push(r);
  }
  return [...groups].map(([model, items]) => {
    const judged = items.filter((r) => r.graded),
      wins = judged.filter((r) => r.verdict === "pass").length;
    const finished = items.filter((run) => run.state === "completed");
    const tokens = finished.map((run) => run.liveTokenTotal).filter(Number.isFinite);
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
function sortModels(a, b) {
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
  const diff = typeof av === "string" ? av.localeCompare(bv) : av - bv;
  return diff * (descending ? -1 : 1) || a.model.localeCompare(b.model);
}
function renderStatsTable(groups, head, body) {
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
