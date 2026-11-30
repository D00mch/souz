"use strict";

const storageKey =
  "souz.scenario-lab.v1" + (demoActor === "alex" ? "" : "." + demoActor);
const time = duration;

function readWorkspace() {
  try {
    const saved = JSON.parse(localStorage.getItem(storageKey) || "null");
    if (saved && Array.isArray(saved.runs) && saved.prefs) return saved;
  } catch {
    /* The demo also works with browser storage disabled. */
  }
  return { runs: [], prefs: { model: "Stand default", outcome: "pass" } };
}
const workspace = readWorkspace();
function save() {
  try {
    localStorage.setItem(storageKey, JSON.stringify(workspace));
  } catch {
    /* Keep the current session usable. */
  }
}
const $ = (selector) => document.querySelector(selector);
const esc = escapeHtml;
function baseOf(key) {
  return workspace.books?.[key]?.base || key;
}
function expectedFor(key, reply) {
  return baseOf(key) === "doctor"
    ? physicians.filter((p) => p.price <= Number(reply)).map((p) => p.link)
    : reply;
}
function labelValue(value) {
  if (value == null) return "—";
  if (Array.isArray(value))
    return value.length
      ? value
          .map((link) => {
            const match = physicians.find((p) => p.link === link);
            return match ? match.name : link;
          })
          .join(", ")
      : t("No deliveries");
  return String(value);
}
function makeRow(
  key,
  input,
  reply,
  bad = false,
  target = expectedFor(key, reply),
) {
  return { id: crypto.randomUUID(), input, reply, target, bad };
}
function newEvaluation(key, row, interactive = false, options = {}) {
  const book = workspace.books[key];
  const model = options.model || book.model;
  const behavior = options.fixtureBehavior || book.behavior;
  const outcome = fixtureOutcome(key, row, model, behavior);
  const run = createFixtureRun(key, {
    id: "R-" + String(workspace.runs.length + 1).padStart(4, "0"),
    example: false,
    model,
    outcome,
    fixtureBehavior: behavior,
    ...options,
  });
  initializeCalls(run);
  Object.assign(run, {
    rowId: row.id,
    snapshot: structuredClone(row),
    promptText: book.prompt,
    template: book.template,
    inputText: book.template.replaceAll("{{input}}", () => row.input),
    environment: {
      bundle: workspace.prefs.bundle || null,
      mcp: workspace.prefs.mcp || "standard",
    },
    interactive,
    graded: false,
    feedback: "",
  });
  workspace.runs.push(run);
  return run;
}
function gradeRun(run) {
  if (run.state !== "completed") return;
  const target = run.snapshot ? run.snapshot.target : run.expected;
  const same =
    Array.isArray(target) && Array.isArray(run.actual)
      ? JSON.stringify([...target].sort()) ===
        JSON.stringify([...run.actual].sort())
      : target === run.actual;
  run.verdict =
    same && (baseOf(run.key) !== "doctor" || !run.actual?.length || run.granted)
      ? "pass"
      : "fail";
  run.graded = true;
}
function completeExample(run, i) {
  run.example = true;
  run.started -= 9000;
  start(run);
  run.elapsed = 600;
  ask(run);
  run.elapsed = 1100;
  answer(run, run.snapshot.reply);
  if (baseOf(run.key) === "doctor") {
    run.elapsed = 1550;
    filterPhysicians(run);
    if (run.state === "delivery") answer(run, "");
  }
  run.elapsed =
    2000 +
    i * 80 +
    (run.calls || []).reduce((total, call) => total + call.durationMs, 0);
  if (run.phase === "action") performAction(run);
  run.elapsed += 350;
  finish(run);
  gradeRun(run);
}

function upgradeEnglishStarters() {
  const legacy = [
    {
      key: "doctor",
      oldPrompt:
        "Find eligible physicians within the user's budget. Send booking links only after the user confirms delivery.",
      inputs: [
        "Find appointments up to RUB 2,200.",
        "My back hurts. Find a physician up to RUB 2,500.",
        "Which appointments cost up to RUB 2,700?",
        "Find a physician within RUB 2,400.",
        "Find appointments within RUB 2,000.",
        "Show me all options up to RUB 4,000.",
      ],
    },
    {
      key: "film",
      oldPrompt:
        "Ask for a film title. Open the selected film on the test player, preserving its release year.",
      inputs: [
        "Open Arrival on the TV.",
        "Play the 1982 version of The Thing.",
        "Put on Dune from 1984.",
        "Play Casablanca.",
        "Open Stalker on the player.",
        "Play Princess Mononoke.",
      ],
    },
    {
      key: "quick",
      oldPrompt:
        "Ask for a reference word and include it verbatim in your reply.",
      inputs: [
        "Check a single reference word.",
        "Keep the capitalization.",
        "Preserve the word boundary.",
      ],
    },
  ];
  const seeds = new Map(
    workspace.runs
      .filter((r) => r.example && !r.reference && r.snapshot)
      .map((r) => [r.rowId, r.snapshot]),
  );
  for (const { key, oldPrompt, inputs } of legacy) {
    const book = workspace.books[key];
    if (!book) continue;
    if (book.prompt === oldPrompt) book.prompt = definitions[key].prompt;
    for (const row of book.rows) {
      const index = inputs.indexOf(row.input);
      const seed = seeds.get(row.id);
      if (
        index < 0 ||
        (row.revision || 1) !== 1 ||
        seed?.input !== row.input ||
        seed.reply !== row.reply ||
        JSON.stringify(seed.target) !== JSON.stringify(row.target)
      )
        continue;
      const [input, reply] = definitions[key].cases[index];
      Object.assign(row, {
        input,
        reply,
        target: expectedFor(key, reply),
        revision: 2,
      });
    }
  }
}

if (!workspace.books) {
  workspace.books = {};
  workspace.runs.filter((r) => r.state === "completed").forEach(gradeRun);
  for (const [key, def] of Object.entries(definitions)) {
    const rows = def.cases.map(([input, reply, bad]) =>
      makeRow(key, input, reply, !!bad),
    );
    workspace.books[key] = {
      model: workspace.prefs.model || "Stand default",
      behavior: "recorded",
      prompt: def.prompt,
      template: def.template,
      rows,
    };
    for (const [i, row] of rows.entries()) {
      const run = newEvaluation(key, row);
      completeExample(run, i);
      if (run.verdict === "fail")
        run.feedback =
          baseOf(key) === "doctor"
            ? "One eligible link is missing."
            : key === "film"
              ? "The player received a different film."
              : "The reference word changed.";
    }
  }
  workspace.starterDataLocale = "ru";
  save();
} else if (workspace.starterDataLocale !== "ru") {
  upgradeEnglishStarters();
  workspace.starterDataLocale = "ru";
  save();
}
let key = "doctor",
  filter = "all",
  tab = "result",
  rowId = null,
  runId = null;
const book = () => workspace.books[key];
const active = (run) =>
  run && ["running", "queued", "waiting", "delivery"].includes(run.state);
function latest(id) {
  if (!id) return undefined;
  const row = book().rows.find((item) => item.id === id);
  return (
    row &&
    workspace.runs.findLast(
      (r) =>
        !r.reference &&
        r.rowId === id &&
        (r.snapshot?.revision || 1) === (row.revision || 1),
    )
  );
}
const selectedRun = () =>
  runId ? workspace.runs.find((r) => r.id === runId) : latest(rowId);
const selectedRow = () =>
  book().rows.find((r) => r.id === rowId) || selectedRun()?.snapshot;
function status(run) {
  if (!run) return ["none", "Not run"];
  if (run.state === "queued") return ["none", "Queued"];
  if (run.state === "running") return ["busy", "Running"];
  if (run.state === "waiting" || run.state === "delivery")
    return ["busy", "Needs reply"];
  if (run.state === "cancelled") return ["none", "Stopped"];
  if (!run.graded) return ["none", "Ungraded"];
  return run.verdict === "pass" ? ["pass", "✓ Passed"] : ["fail", "× Failed"];
}
function statusTag(run) {
  const [cls, name] = status(run);
  return '<span class="status ' + cls + '">' + t(name) + "</span>";
}
function setConfig() {
  const def = definitions[key],
    b = book();
  $("#dataset").value = key;
  $("#model").value = b.model;
  $("#behavior").value = b.behavior;
  $("#prompt").value = b.prompt;
  $("#template").value = b.template;
  $("#tools").innerHTML = def.tools
    .map((t) => "<code>" + esc(t) + "</code>")
    .join("");
  $("#grader").textContent = t(def.grader);
  $("#bundle-name").textContent = workspace.prefs.bundle || t("Starter bundle");
  $("#mcp-profile").value = workspace.prefs.mcp || "standard";
  document.title = shownScenario(key) + " · " + t("Scenarios") + " · Souz";
}
function renderTable() {
  const rows = book().rows,
    results = rows.map((r) => latest(r.id));
  const failed = results.filter(
    (r) => r?.graded && r.verdict === "fail",
  ).length;
  const graded = results.filter((r) => r?.graded).length;
  const running = workspace.runs.some((r) => r.key === key && active(r));
  $("#run").textContent = t(running ? "Stop run" : "▷ Run dataset");
  $("#grade").disabled = !results.some(
    (r) => r?.state === "completed" && !r.graded,
  );
  $("#count").textContent = rows.length;
  $("#summary").textContent = graded
    ? language === "ru"
      ? `Пройдено ${graded - failed} из ${graded}`
      : `${graded - failed} of ${graded} passed`
    : t("No graded examples");
  $("#filters").innerHTML = [
    ["all", t("All examples")],
    ["fail", t("Failed") + " · " + failed],
  ]
    .map(
      ([val, name]) =>
        '<button data-filter="' +
        val +
        '" aria-pressed="' +
        (filter === val) +
        '">' +
        t(name) +
        "</button>",
    )
    .join("");
  $("#rows").innerHTML =
    rows
      .map((row, i) => {
        const run = results[i];
        if (filter === "fail" && (!run?.graded || run.verdict !== "fail"))
          return "";
        return (
          '<tr data-row="' +
          esc(row.id) +
          '" class="' +
          (rowId === row.id ? "selected" : "") +
          '"><td>' +
          String(i + 1).padStart(2, "0") +
          '</td><td><button class="row-open" aria-label="' +
          (language === "ru" ? "Разобрать пример " : "Inspect example ") +
          (i + 1) +
          '"><span class="cell">' +
          esc(row.input) +
          '</span></button></td><td><span class="cell">' +
          esc(labelValue(row.target)) +
          '</span></td><td><span class="cell">' +
          esc(labelValue(run?.actual)) +
          "</span></td><td>" +
          statusTag(run) +
          '</td><td><span class="cell feedback-preview">' +
          esc(run?.feedback || "—") +
          "</span></td></tr>"
        );
      })
      .join("") ||
    '<tr><td colspan="6" class="empty">' +
      t("No failed examples.") +
      "</td></tr>";
}
function inspector() {
  const host = $("#inspector");
  if (!rowId && !runId) {
    host.hidden = true;
    return;
  }
  host.hidden = false;
  const run = selectedRun(),
    row = selectedRow();
  const n = book().rows.findIndex((r) => r.id === rowId);
  const allTabs = [
    ["result", "Result"],
    ["conversation", "Conversation"],
    ["trace", "Trace"],
    ["usage", "LLM calls"],
    ["configuration", "Run configuration"],
  ];
  const open = new Set(
    [...host.querySelectorAll("details[open]")].map((d) => d.dataset.step),
  );
  const buttons = allTabs
    .map(
      ([val, name]) =>
        '<button data-tab="' +
        val +
        '" aria-pressed="' +
        (tab === val) +
        '">' +
        t(name) +
        "</button>",
    )
    .join("");
  const target = run?.snapshot
    ? run.snapshot.target
    : row
      ? row.target
      : run?.expected;
  let body = "";
  if (tab === "result") {
    body =
      '<div class="comparison"><div><span class="subhead">' +
      t("Expected") +
      '</span><div class="value">' +
      esc(labelValue(target)) +
      '</div></div><div><span class="subhead">' +
      t("Observed output") +
      '</span><div class="value ' +
      (run?.verdict === "fail" ? "mismatch" : "") +
      '">' +
      esc(labelValue(run?.actual)) +
      "</div></div></div>";
    if (run)
      body +=
        '<label><span class="subhead">' +
        t("Reviewer feedback") +
        '</span><textarea class="annotation" id="feedback" rows="2" maxlength="1500" placeholder="' +
        t("Add feedback") +
        '">' +
        esc(run.feedback || "") +
        "</textarea></label>";
  } else if (tab === "conversation") {
    body =
      '<div class="transcript">' +
      (run?.messages || [])
        .map(
          (m) =>
            "<div><b>" +
            esc(t(m.who)) +
            "</b><time>+" +
            time(m.at) +
            (run.dialogueLocale === "ru" ? '</time><p lang="ru">' : "</time><p>") +
            esc(m.text) +
            "</p></div>",
        )
        .join("") +
      "</div>";
    if (run?.interactive && run.state === "waiting")
      body +=
        '<form class="inline-reply" id="reply-form"><input aria-label="' +
        esc(t(scenarios[key].label)) +
        '" name="reply" required maxlength="120" ' +
        (baseOf(key) === "doctor"
          ? 'type="number" min="1" max="1000000"'
          : "") +
        ' value="' +
        esc(row?.reply || scenarios[key].initial) +
        '"><button class="primary">' +
        t("Send reply") +
        "</button></form>";
    if (run?.interactive && run.state === "delivery")
      body +=
        '<button data-do="deliver">' + t("Send booking links") + "</button>";
  } else if (tab === "usage") {
    body = renderUsage(run);
  } else if (tab === "trace") {
    body =
      '<div class="trace">' +
      (run?.events || [])
        .map(
          (e, i) =>
            '<details data-step="' +
            i +
            '" ' +
            (open.has(String(i)) ? "open" : "") +
            "><summary>" +
            esc(t(e.title)) +
            "<time>+" +
            time(e.at) +
            "</time></summary><pre>" +
            esc(JSON.stringify(e.data, null, 2)) +
            "</pre></details>",
        )
        .join("") +
      "</div>";
  } else if (run) {
    body =
      '<div class="aux">' +
      esc(t(run.model)) +
      " · " +
      t("Simulated fixture") +
      '</div><div class="aux">' +
      (run.environment
        ? t("Skill bundle") +
          " · " +
          esc(run.environment.bundle || t("Starter bundle")) +
          " / MCP · " +
          t(
            run.environment.mcp === "isolated"
              ? "Isolated fixtures"
              : "Stand fixtures",
          )
        : t("Legacy settings unavailable")) +
      '</div><span class="subhead">' +
      t("Developer message") +
      '</span><pre class="run-prompt">' +
      esc(run.promptText ?? t("Unavailable for this older run.")) +
      '</pre><span class="subhead">' +
      t("User message") +
      '</span><pre class="run-prompt">' +
      esc(run.inputText ?? run.messages[0]?.text ?? "") +
      "</pre>";
  }
  if (!run && tab !== "result")
    body = '<p class="muted">' + t("Run this example to inspect it.") + "</p>";
  const canRun = !!row && !active(latest(row.id));
  host.innerHTML =
    '<div class="inspect-head"><div><h2>' +
    (n >= 0
      ? t("Example") + " " + String(n + 1).padStart(2, "0")
      : t("Saved run")) +
    (run
      ? '<span class="ref">' +
        esc(run.id) +
        " · " +
        time(run.elapsed) +
        "</span>"
      : "") +
    '</h2></div><div class="toolbar-controls">' +
    (canRun
      ? '<button data-do="edit">' +
        t("Edit row") +
        '</button><button data-do="single">' +
        t("Run example") +
        '</button><button data-do="manual">' +
        t("Interactive run") +
        "</button>"
      : "") +
    (active(run) ? '<button data-do="stop">' + t("Stop") + "</button>" : "") +
    '<button class="ghost" data-do="close" aria-label="' +
    t("Close inspector") +
    '">×</button></div></div><div class="tabs">' +
    buttons +
    '</div><div class="inspector-body">' +
    body +
    "</div>";
}
function refresh(detail = true) {
  if (location.hash === "#models") {
    renderModelStats();
    return;
  }
  renderTable();
  if (detail) inspector();
}
function select(id, historyId = null) {
  rowId = id;
  runId = historyId;
  tab = "result";
  $("#inspector").innerHTML = "";
  refresh();
}
function readRoute() {
  const [page, arg] = location.hash.slice(1).split("/");
  const models = page === "models";
  $("#dataset").hidden = models;
  $("#dataset").previousElementSibling.hidden = models;
  $(".layout").hidden = models;
  $("#models-page").hidden = !models;
  $("#models-nav").setAttribute("aria-pressed", String(models));
  if (models) {
    document.title = t("Model statistics") + " · Souz";
    renderModelStats();
    return;
  }
  key = Object.hasOwn(scenarios, arg) && page === "scenario" ? arg : "doctor";
  rowId = null;
  runId = null;
  filter = "all";
  tab = "result";
  $("#inspector").innerHTML = "";
  if (page === "run") {
    const run = workspace.runs.find((r) => r.id === arg);
    if (run) {
      key = run.key;
      rowId = run.rowId || null;
      runId = run.id;
    }
  }
  setConfig();
  refresh();
  if (page === "history") showHistory();
}
function showHistory() {
  $("#history-list").innerHTML = [...workspace.runs]
    .reverse()
    .map(
      (r) =>
        '<button class="hist-item" data-history="' +
        esc(r.id) +
        '"><small>' +
        esc(r.id) +
        "</small><span>" +
        esc(shownScenario(r.key)) +
        (r.example ? " · " + t("Example") : "") +
        "</span>" +
        statusTag(r) +
        "</button>",
    )
    .join("");
  if (!$("#history-dialog").open) $("#history-dialog").showModal();
}
function stop(run) {
  if (!active(run)) return;
  run.state = "cancelled";
  run.elapsed = Math.max(0, Date.now() - run.started);
  event(run, "Run stopped", { reason: "Stopped by user" });
}
function queue(row, interactive = false, delay = 0) {
  const run = newEvaluation(key, row, interactive);
  run.state = "queued";
  run.next = Date.now() + delay;
  return run;
}
function tick() {
  const changed = new Set();
  for (const r of workspace.runs) {
    if (!active(r) || Date.now() < r.next) continue;
    if (
      r.interactive !== false &&
      (r.state === "waiting" || r.state === "delivery")
    )
      continue;
    if (r.state === "queued") {
      r.started = Date.now();
      r.state = "running";
      start(r);
    } else {
      r.elapsed = Math.max(0, Date.now() - r.started);
      stepFixture(r, r.snapshot?.reply);
      if (r.batchId && r.state === "completed") gradeRun(r);
    }
    r.next = Date.now() + 450;
    changed.add(r.id);
  }
  if (changed.size) {
    save();
    const selected = selectedRun();
    if (workspace.runs.some((r) => changed.has(r.id) && r.key === key)) {
      const field =
        $("#inspector").contains(document.activeElement) &&
        document.activeElement.matches("textarea,input");
      refresh(!field && changed.has(selected?.id));
    }
    if (location.hash === "#models") renderModelStats();
    if ($("#history-dialog").open) showHistory();
  }
}
$("#dataset").onchange = (e) => {
  if (e.target.value === "new") {
    e.target.value = key;
    openScenarioCreator();
    return;
  }
  const hash = "#scenario/" + e.target.value;
  if (hash === location.hash) readRoute();
  else location.hash = hash;
};
for (const [id, prop] of [
  ["model", "model"],
  ["behavior", "behavior"],
  ["prompt", "prompt"],
  ["template", "template"],
]) {
  $("#" + id).addEventListener("input", (e) => {
    book()[prop] = e.target.value;
    save();
  });
}
$("#filters").onclick = (e) => {
  const b = e.target.closest("[data-filter]");
  if (b) {
    filter = b.dataset.filter;
    renderTable();
  }
};
$("#rows").onclick = (e) => {
  const tr = e.target.closest("[data-row]");
  if (tr) select(tr.dataset.row);
};
$("#run").onclick = () => {
  const running = workspace.runs.filter((r) => r.key === key && active(r));
  if (running.length) running.forEach(stop);
  else {
    filter = "all";
    runId = null;
    book().rows.forEach((row, i) => queue(row, false, i * 260));
  }
  save();
  refresh();
};
$("#grade").onclick = () => {
  for (const row of book().rows) {
    const r = latest(row.id);
    if (r) gradeRun(r);
  }
  save();
  refresh();
  $("#announce").textContent = $("#summary").textContent;
};
$("#history").onclick = showHistory;
$("#history-list").onclick = (e) => {
  const b = e.target.closest("[data-history]");
  if (b) {
    $("#history-dialog").close();
    const h = "#run/" + b.dataset.history;
    if (location.hash === h) readRoute();
    else location.hash = h;
  }
};
$("#inspector").addEventListener("input", (e) => {
  if (e.target.id === "feedback" && selectedRun()) {
    selectedRun().feedback = e.target.value;
    save();
    renderTable();
  }
});
$("#inspector").onclick = (e) => {
  const b = e.target.closest("button");
  if (!b) return;
  if (b.dataset.tab) {
    tab = b.dataset.tab;
    inspector();
    return;
  }
  const action = b.dataset.do,
    r = selectedRun(),
    row = selectedRow();
  if (action === "close") {
    select(null);
    return;
  }
  if (action === "edit") {
    openEditor(row);
    return;
  }
  if (action === "stop") stop(r);
  if (action === "deliver") {
    r.elapsed = Date.now() - r.started;
    answer(r, "");
  }
  if (action === "single" || action === "manual") {
    if (!row || active(latest(row.id))) return;
    const n = queue(row, action === "manual");
    runId = n.id;
    tab = action === "manual" ? "conversation" : "trace";
  }
  if (action) {
    save();
    refresh();
  }
};
$("#inspector").addEventListener("submit", (e) => {
  if (e.target.id !== "reply-form") return;
  e.preventDefault();
  const r = selectedRun(),
    value = e.target.elements.reply.value.trim();
  if (value && r?.state === "waiting") {
    r.elapsed = Date.now() - r.started;
    answer(r, value);
    save();
    refresh();
  }
});
let editingId = null;
function openEditor(row = null) {
  editingId = row?.id || null;
  $("#add-dialog h2").textContent = t(row ? "Edit example" : "Add example");
  $("#add-form button[type=submit]").textContent = row
    ? t("Save changes")
    : t("Add example");
  const f = $("#add-form");
  f.reset();
  f.elements.reply.type = baseOf(key) === "doctor" ? "number" : "text";
  if (baseOf(key) === "doctor") {
    f.elements.reply.min = 1;
    f.elements.reply.max = 1000000;
  }
  $("#reply-label").textContent = t(scenarios[key].label);
  $("#expected-label").textContent =
    baseOf(key) === "doctor"
      ? t("Expected booking links (one fixture URL per line)")
      : t("Expected output");
  f.elements.expected.required = baseOf(key) !== "doctor";
  if (row) {
    f.elements.input.value = row.input;
    f.elements.reply.value = row.reply;
    f.elements.expected.value = Array.isArray(row.target)
      ? row.target.join("\n")
      : row.target;
  }
  $("#add-dialog").showModal();
}
$("#add").onclick = () => openEditor();
$("#add-form").elements.reply.oninput = (e) => {
  const f = e.target.form;
  const result = expectedFor(key, e.target.value);
  f.elements.expected.value = Array.isArray(result)
    ? result.join("\n")
    : result;
};
$("#add-form").onsubmit = (e) => {
  e.preventDefault();
  const f = e.target,
    raw = f.elements.expected.value.trim(),
    input = f.elements.input.value.trim(),
    reply = f.elements.reply.value.trim();
  if (!input || !reply) return;
  const target =
    baseOf(key) === "doctor"
      ? raw
          .split(/\r?\n/)
          .map((x) => x.trim())
          .filter(Boolean)
      : raw;
  let row = book().rows.find((item) => item.id === editingId);
  if (row) {
    Object.assign(row, {
      input,
      reply,
      target,
      revision: (row.revision || 1) + 1,
    });
  } else {
    row = makeRow(key, input, reply, false, target);
    book().rows.push(row);
  }
  filter = "all";
  save();
  $("#add-dialog").close();
  select(row.id);
};
document
  .querySelectorAll("[data-close]")
  .forEach((b) => (b.onclick = () => b.closest("dialog").close()));
$("#mobile-config").onclick = (e) => {
  const on = $(".config-inner").classList.toggle("visible");
  e.currentTarget.setAttribute("aria-expanded", String(on));
};
function accessWorkspace(actor) {
  const previous = preference("sessionStorage", demoActorKey);
  remember("sessionStorage", demoActorKey, actor);
  if (
    actor !== demoActor &&
    preference("sessionStorage", demoActorKey) === actor
  ) {
    history.replaceState(null, "", location.pathname + location.search);
    location.reload();
    return;
  }
  $("#account-dialog").close();
  if (!previous && !workspace.tourSeen && !location.hash) startTour();
}
function showAccount() {
  $("#account-close").hidden = !preference("sessionStorage", demoActorKey);
  $("#account-dialog").showModal();
}
const name = demoActor === "alex" ? "Alex" : "Sam";
$("#account-name").textContent = name;
$("#account .avatar").textContent = name[0];
$("#account").onclick = showAccount;
$("#account-dialog").addEventListener("cancel", (e) => {
  if (!preference("sessionStorage", demoActorKey)) e.preventDefault();
});
for (const button of document.querySelectorAll("[data-person]"))
  button.onclick = () => accessWorkspace(button.dataset.person);
$("#choose-bundle").onclick = () => $("#bundle-file").click();
$("#bundle-file").onchange = (e) => {
  const file = e.target.files[0];
  if (!file || !/\.zip$/i.test(file.name)) return;
  workspace.prefs.bundle = file.name;
  $("#bundle-name").textContent = file.name;
  save();
};
$("#mcp-profile").onchange = (e) => {
  workspace.prefs.mcp = e.target.value;
  save();
};
for (const button of document.querySelectorAll("[data-lang]"))
  button.onclick = () => {
    language = button.dataset.lang;
    remember("localStorage", demoLanguageKey, language);
    applyLanguage();
    setConfig();
    updateStatsOptions();
    renderRates();
    refresh();
    if (location.hash === "#models")
      document.title = t("Model statistics") + " · Souz";
    if ($("#history-dialog").open) showHistory();
    if ($("#tour").open) placeTour();
  };
initializeInsights();
window.addEventListener("hashchange", readRoute);
readRoute();
if (!["alex", "sam"].includes(savedActor)) showAccount();
setInterval(tick, 160);
