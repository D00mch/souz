"use strict";

function renderUsage(run) {
  if (!run?.calls)
    return (
      '<p class="aux">' +
      t("Per-call measurements were not recorded for this run.") +
      "</p>"
    );
  if (!run.calls.length)
    return (
      '<p class="aux">' +
      t("Waiting for the first simulated LLM call.") +
      "</p>"
    );
  const cost = sumKnown(run.calls.map((c) => estimatedCost(c, run.rateCard)));
  return (
    '<div class="usage-summary"><b>' +
    (language === "ru"
      ? "Вызовов LLM: " + run.calls.length
      : run.calls.length + " LLM calls") +
    "</b><span>" +
    t("Run elapsed") +
    " " +
    time(run.elapsed) +
    "</span><span>" +
    t("Summed LLM time") +
    " " +
    time(sumKnown(run.calls.map((c) => c.durationMs))) +
    "</span><span>" +
    t("Estimated") +
    " " +
    money(cost) +
    "</span></div>" +
    renderCallTable(run)
  );
}
let statsDetail = null;
function renderModelStats() {
  const scenario = $("#stats-scenario").value || "all",
    batch = $("#stats-batch").value || "all";
  const items = workspace.runs.filter(
    (r) =>
      (scenario === "all" || r.key === scenario) &&
      (batch === "all" || r.batchId === batch),
  );
  const groups = aggregateRuns(items).sort(sortModels);
  renderStatsTable(groups, $("#stats-head"), $("#stats-body"));
  $("#stats-note").textContent = t(
    "Browser history · Simulated results and prices. Success = passed / graded attempts. Ungraded and stopped runs count toward Runs. Per-run averages use completed runs with measurements.",
  );
  const running = workspace.runs.filter((r) => r.batchId && active(r)).length;
  $("#compare").disabled = running > 0;
  const detail = groups.find((g) => g.model === statsDetail);
  $("#comparison-progress").textContent = running
    ? language === "ru"
      ? `Идёт сравнение. Активных запусков: ${running}.`
      : running + " comparison attempts in progress."
    : "";
  if (detail) {
    const div = document.createElement("div");
    div.className = "model-runs";
    div.innerHTML =
      "<h2>" +
      esc(t(detail.model)) +
      " · " +
      (language === "ru" ? "Запусков: " + detail.runs : detail.runs + " runs") +
      "</h2>" +
      [...detail.items]
        .reverse()
        .map(
          (r) =>
            '<a href="#run/' +
            esc(r.id) +
            '">' +
            esc(r.id) +
            " · " +
            esc(shownScenario(r.key)) +
            " · " +
            esc(t(status(r)[1])) +
            "</a>",
        )
        .join("");
    $("#comparison-progress").append(div);
  }
}
function updateStatsOptions() {
  const sc = $("#stats-scenario"),
    val = sc.value || workspace.statsView?.scenario || "all";
  sc.replaceChildren(
    new Option(t("All scenarios"), "all"),
    ...Object.entries(workspace.books).map(
      ([id, b]) => new Option(shownScenario(id), id),
    ),
  );
  sc.value = val;
  const batch = $("#stats-batch"),
    previous = batch.value || workspace.statsView?.batch || "all";
  batch.replaceChildren(
    new Option(t("All time"), "all"),
    ...Object.entries(workspace.batches || {})
      .reverse()
      .map(
        ([id, label]) =>
          new Option(
            id === "sample-suite"
              ? t("Sample matched batch")
              : typeof label === "string"
                ? label
                : (label.scope === "all"
                    ? t("All scenarios")
                    : shownScenario(label.scope)) +
                  " · " +
                  new Date(label.at).toLocaleString(locale()),
            id,
          ),
      ),
  );
  batch.value = previous;
}
function rememberStatsView() {
  workspace.statsView = {
    scenario: $("#stats-scenario").value,
    batch: $("#stats-batch").value,
  };
  save();
}
function fixtureOutcome(key, row, model, behavior) {
  return behavior === "recorded" ? recordedOutcome(baseOf(key), row.reply, model, row.bad) : behavior;
}
function benchmarkRows(seed) {
  const scope = seed ? "all" : $("#stats-scenario").value;
  const id = seed ? "sample-suite" : crypto.randomUUID(),
    date = new Date();
  workspace.batches[id] = seed
    ? "Sample matched batch"
    : { scope, at: date.toISOString() };
  const sampleRuns = seed
    ? workspace.runs.filter((r) => r.example && r.snapshot && !r.batchId)
    : [];
  const cases = seed
    ? sampleRuns.map((r) => [r.key, r.snapshot, r])
    : Object.entries(workspace.books)
        .filter(([k]) => scope === "all" || k === scope)
        .flatMap(([k, b]) => b.rows.map((row) => [k, row, null]));
  cases.forEach(([k, row, source], i) => {
    modelNames.forEach((model) => {
      const behavior = seed ? "recorded" : workspace.books[k].behavior;
      const r = newEvaluation(k, row, false, {
        model,
        fixtureBehavior: behavior,
        batchId: id,
      });
      if (seed) {
        Object.assign(r, {
          reference: true,
          promptText: source.promptText,
          template: source.template,
          inputText: source.inputText,
        });
        completeExample(r, i);
      } else {
        r.state = "queued";
        r.next = Date.now() + i * 130;
      }
    });
  });
  save();
  updateStatsOptions();
  if (!seed) {
    $("#stats-batch").value = id;
    rememberStatsView();
    statsDetail = null;
    renderModelStats();
  }
}
function installScenario(id, b) {
  scenarios[id] = { ...scenarios[b.base], base: b.base, name: b.name };
  definitions[id] = definitions[b.base];
  const picker = $("#dataset");
  picker.add(
    new Option(b.name, id),
    picker.querySelector('option[value="new"]'),
  );
}
function openScenarioCreator() {
  const f = $("#new-scenario-form");
  f.reset();
  f.elements.base.value = baseOf(key);
  $("#new-scenario").showModal();
}
const tourSteps = [
  [
    "#dataset",
    "Choose or create a scenario",
    "Choose a dataset here. Select + New scenario to copy a starter, give it a name, and keep your own prompts and examples.",
  ],
  [
    "#add",
    "Add a test case",
    "Set the request, scripted reply, and expected result. Selecting a row lets you edit it or inspect a run.",
  ],
  [
    "#run",
    "Run and grade",
    "Run dataset replays the examples. Use Grade to score the outputs, then select Failed to inspect a mismatch.",
  ],
  [
    "#models-nav",
    "Compare models",
    "Models shows success rates, latency, token use, and estimated cost. For individual calls, open an example and select LLM calls.",
  ],
];
const { startTour, placeTour } = setupTour(tourSteps, () => {
  if (location.hash === "#models") location.hash = "scenario/" + key;
}, () => { workspace.tourSeen = true; save(); });
function renderRates() {
  $("#rates").innerHTML = miniTable(
    ["Demo profile", "Input", "Cached input", "Output"],
    modelNames.map((m) => [
      m,
      "$" + demoRates[m].input,
      "$" + demoRates[m].cached,
      "$" + demoRates[m].output,
    ]),
  );
}
function initializeInsights() {
  for (const [id, b] of Object.entries(workspace.books))
    if (b.base) installScenario(id, b);
  if (!workspace.batches) {
    workspace.batches = {};
    benchmarkRows(true);
  }
  updateStatsOptions();
  renderRates();
  $("#models-nav").onclick = () => {
    location.hash = "models";
  };
  $("#back-examples").onclick = () => {
    location.hash = "scenario/" + key;
  };
  $("#stats-head").onclick = (e) => {
    const b = e.target.closest("[data-sort]");
    if (!b) return;
    descending =
      statsSort === b.dataset.sort
        ? !descending
        : !["model", "latency", "elapsed", "cost"].includes(b.dataset.sort);
    statsSort = b.dataset.sort;
    renderModelStats();
  };
  $("#stats-body").onclick = (e) => {
    const b = e.target.closest("[data-model]");
    if (b) {
      statsDetail = statsDetail === b.dataset.model ? null : b.dataset.model;
      renderModelStats();
    }
  };
  $("#stats-batch").onchange = $("#stats-scenario").onchange = () => {
    rememberStatsView();
    statsDetail = null;
    renderModelStats();
  };
  $("#compare").onclick = () => benchmarkRows(false);
  $("#new-scenario-form").onsubmit = (e) => {
    e.preventDefault();
    const f = e.target,
      name = f.elements.name.value.trim();
    if (!name) return;
    const base = f.elements.base.value,
      id = "personal-" + crypto.randomUUID(),
      b = structuredClone(workspace.books[base]);
    b.base = base;
    b.name = name;
    b.rows = b.rows.map((row) => ({ ...row, id: crypto.randomUUID() }));
    workspace.books[id] = b;
    installScenario(id, b);
    save();
    updateStatsOptions();
    $("#new-scenario").close();
    location.hash = "scenario/" + id;
  };
  if (
    ["alex", "sam"].includes(savedActor) &&
    !workspace.tourSeen &&
    (!location.hash || location.hash.startsWith("#scenario/"))
  )
    requestAnimationFrame(startTour);
}
