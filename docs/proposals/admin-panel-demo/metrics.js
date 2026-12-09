"use strict";

const escapeHtml = (value) =>
  String(value).replace(
    /[&<>"']/g,
    (ch) =>
      ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[
        ch
      ],
  );
function estimatedCost(call, card) {
  const values = [
    call.inputTokens,
    call.outputTokens,
    call.cachedInputTokens,
    card?.input,
    card?.cached,
    card?.output,
  ];
  if (
    !values.every((n) => Number.isFinite(n) && n >= 0) ||
    call.cachedInputTokens > call.inputTokens
  )
    return null;
  return (
    ((call.inputTokens - call.cachedInputTokens) * card.input +
      call.cachedInputTokens * card.cached +
      call.outputTokens * card.output) /
    1e6
  );
}
const money = (n) =>
  Number.isFinite(n)
    ? n.toLocaleString(locale(), {
        style: "currency",
        currency: "USD",
        currencyDisplay: "narrowSymbol",
        minimumFractionDigits: 5,
        maximumFractionDigits: 5,
      })
    : "—";
const numberText = (n) =>
  Number.isFinite(n)
    ? n.toLocaleString(locale(), { maximumFractionDigits: 0 })
    : "—";
function sumKnown(values) {
  return values.length && values.every(Number.isFinite)
    ? values.reduce((a, b) => a + b, 0)
    : null;
}
function renderCallTable(run) {
  const lines = run.calls.map((c) => [
    c.number,
    c.turn,
    t(c.kind),
    c.model,
    Number.isFinite(c.durationMs)
      ? numberText(c.durationMs) + " " + t("ms")
      : "—",
    numberText(c.inputTokens),
    numberText(c.cachedInputTokens),
    numberText(c.outputTokens),
    money(estimatedCost(c, run.rateCard)),
    t(c.status),
  ]);
  return (
    miniTable(
      [
        "Call",
        "Turn",
        "Purpose",
        "Model",
        "Latency",
        "Input",
        "Cached input",
        "Output",
        "Est. USD",
        "Status",
      ],
      lines,
    ) +
    '<p class="stats-note">' +
    t(
      "Simulated calls · Cached tokens are part of input. Estimates use the saved illustrative rate card",
    ) +
    " " +
    escapeHtml(run.rateCard?.version || t("unknown")) +
    ".</p>"
  );
}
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
  ["calls", "LLM calls"],
  ["latency", "Avg call"],
  ["elapsed", "Median run"],
  ["tokens", "Avg tokens / run"],
  ["cost", "Avg USD / run"],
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
    const observed = items.filter((r) => !r.live && Array.isArray(r.calls)),
      calls = observed.flatMap((r) => r.calls);
    const finished = items.filter((r) => r.state === "completed"),
      costs = [],
      tokens = [];
    for (const r of finished) {
      const charges = sumKnown(
        (r.calls || []).map((c) => estimatedCost(c, r.rateCard)),
      );
      const usage = r.live ? r.liveTokenTotal ?? null : sumKnown(
        (r.calls || []).flatMap((c) => [c.inputTokens, c.outputTokens]),
      );
      if (charges !== null) costs.push(charges);
      if (usage !== null) tokens.push(usage);
    }
    return {
      model,
      items,
      runs: items.length,
      scenarios: new Set(items.map((r) => r.key)).size,
      wins,
      graded: judged.length,
      rate: judged.length ? wins / judged.length : null,
      calls: observed.length ? calls.length : null,
      measured: observed.length,
      latency: mean(calls.map((c) => c.durationMs).filter(Number.isFinite)),
      elapsed: median(finished.map((r) => r.elapsed).filter(Number.isFinite)),
      tokens: mean(tokens),
      tokenCoverage: tokens.length,
      cost: mean(costs),
      costCoverage: costs.length,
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
function renderStatsTable(groups, head, body, { interactiveModels = true } = {}) {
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
          interactiveModels
            ? '<button class="model-detail" data-model="' + escapeHtml(g.model) + '">' + label + "</button>"
            : label,
          g.runs,
          g.scenarios,
          "<strong>" + pct + "</strong>" +
            (g.graded ? '<small title="' + escapeHtml(t("Passed / graded runs")) + '">' +
              g.wins + " / " + g.graded + "</small>" : ""),
          numberText(g.calls) +
            (g.measured > 0 && g.measured < g.runs
              ? "<small>" +
                g.measured +
                " / " +
                g.runs +
                " " +
                t("logged") +
                "</small>"
              : ""),
          g.latency == null ? "—" : numberText(g.latency) + " " + t("ms"),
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
          g.costCoverage > 0 && g.costCoverage < g.completed
            ? '<span title="' + escapeHtml(t("Completed runs with a known cost")) + " · " +
              g.costCoverage + " / " + g.completed + '">' + money(g.cost) + "</span>"
            : money(g.cost),
        ];
        return (
          "<tr>" + cells.map((c) => "<td>" + c + "</td>").join("") + "</tr>"
        );
      })
      .join("") ||
    '<tr><td colspan="9">' + t("No runs match these filters.") + "</td></tr>";
}
