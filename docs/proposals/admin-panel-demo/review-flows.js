"use strict";

// ScenarioFixture.kt in main (8745c7c) supplies the turns, links and Moscow calendar.
const flowDoctors = [
  ["Вера Ким", 3900, "vera-kim-494"], ["Анна Петрова", 2200, "anna-petrova-317"],
  ["Сергей Волков", 3100, "sergei-volkov-526"], ["Иван Соколов", 2400, "ivan-sokolov-668"],
  ["Олег Лебедев", 2700, "oleg-lebedev-802"],
];
const liveDemoScenarios = {
  "demo-trains-success":"Test scenario — success",
  "demo-trains-error":"Test scenario — error",
};
const previewScenarioKeys = ["clinic", "train", "theatre", "film", "quick", "sequence"];

function availableScenarioKeys() {
  if (liveOwner) return Object.keys(liveDemoScenarios);
  return previewScenarioKeys.concat(Object.keys(scenarios).filter((key) => scenarios[key].base));
}

function flowDates(at = Date.now()) {
  const today = new Intl.DateTimeFormat("sv-SE", {timeZone:"Europe/Moscow", year:"numeric", month:"2-digit", day:"2-digit"}).format(at);
  const utc = new Date(today + "T00:00:00Z");
  const days = (3 - utc.getUTCDay() + 7) % 7 || 7;
  const date = (offset) => new Date(+utc + (days + offset) * 86400000).toISOString().slice(0, 10);
  return {doctor: date(0), train: date(2), theatre: date(3)};
}
function flowTurns(key, dates) {
  if (Object.hasOwn(liveDemoScenarios, key)) return [
    "Покажи два тестовых поезда из Санкт-Петербурга в Рыбинск на " + dates.train +
      ". Используй инструмент demo.trains с операцией schedule.",
    "Какой из этих поездов отправляется после полудня?",
    key === "demo-trains-error"
      ? "Проверь, есть ли места на этот поезд. Используй demo.trains с операцией availability и той же датой."
      : "Назови только номер этого поезда и время отправления.",
  ];
  if (key === "budget-report") return [
    "Используй Calculator. Посчитай бюджет поездки для четырёх человек: билеты по 1875 ₽ и обед по 940 ₽ на человека, аренда зала 3650 ₽ на всех. Добавь резерв 12% от общей суммы. Пока только расчёт.",
    "С помощью NewFile создай в моей песочнице текстовый отчёт с уникальным именем на souz-panel-budget- и расширением .txt. Запиши строку «ИТОГО-ЭКСКУРСИЯ: » и сумму с резервом из предыдущего ответа. Назови файл. Никуда его не отправляй.",
    "Через SearchFileContent найди по фразе «ИТОГО-ЭКСКУРСИЯ» строку в файле, который ты только что создал, и процитируй её. Если совпадений несколько, используй именно файл из нашего диалога.",
  ];
  if (key === "clinic") return [
    "Найди пять терапевтов в Москве рядом с Новослободской в ближайшую среду после сегодняшнего дня в 18:00. Пока только список.",
    "Обнови поиск с ограничением по цене. Покажи только тех, у кого приём стоит не больше 2500 рублей.",
    "Пришли в Телеграм обе ссылки на варианты до 2500 рублей.",
  ];
  if (key === "train") return [
    "Покажи два прямых поезда из Санкт-Петербурга в Рыбинск на " + dates.train + ". Пока только расписание.",
    "Пришли в Телеграм ссылку на тот, который отправляется после полудня.",
  ];
  return [
    "Подбери два спектакля в Москве на " + dates.theatre + ". Пока только варианты со временем начала.",
    "Пришли в Телеграм ссылку на спектакль, который начинается в 19:30.",
  ];
}
const flowTitles = {clinic:"Find a physician", train:"Train timetable", theatre:"Theatre listings"};
if (liveOwner) Object.assign(flowTitles, {"budget-report":"Budget report"}, liveDemoScenarios);
for (const [key, name] of Object.entries(flowTitles)) {
  const turns = flowTurns(key, flowDates());
  scenarios[key] = {name, prompt: turns[0], initial: turns[1],
    check: key === "budget-report" ? "Budget matches the saved report" : "Requested links match the result"};
}
scenarios.sequence = {name:"Scenario sequence", check:"Each step meets its check"};
const sequenceKey = "souz.review.v1." + demoActor + ".sequence";
let sequenceKeys = ["clinic", "train", "theatre"];
try {
  const saved = JSON.parse(preference("localStorage", sequenceKey));
  if (Array.isArray(saved) && saved.length >= 2 && saved.every((k) => typeof k === "string" && k !== "sequence")) sequenceKeys = saved;
} catch { /* Use the skill-switch sequence. */ }

function buildParts(key, at) {
  const dates = flowDates(at);
  return (key === "sequence" ? sequenceKeys : [key]).map((k) => {
    const spec = scenarios[k], template = fixtureBase(k);
    const base = template === "doctor" ? "clinic" : template;
    const turns = flowTitles[base] ? flowTurns(base, dates) : [spec.prompt, spec.initial];
    if (spec.base) {
      turns[0] = spec.prompt;
      turns[1] = spec.initial;
    }
    return {key:k, base, name:spec.name, personal:!!spec.base, turns, dates};
  });
}
function partName(part) { return part.personal ? part.name : t(part.name); }
function prepareFlow(run, source, previewParts) {
  if (source && !source.parts) return;
  if (run.key !== "sequence" && fixtureBase(run.key) !== "doctor" && !flowTitles[fixtureBase(run.key)]) return;
  run.parts = source?.parts ? structuredClone(source.parts) : previewParts ?? buildParts(run.key, run.started);
  run.partIndex = 0;
  run.inputs = run.parts.map(() => []);
  run.playback = source?.inputs ? source.inputs.map((inputs, i) =>
    inputs.concat((source.playback?.[i] || []).slice(inputs.length))) : [];
  run.results = [];
  run.deliveries = [];
  run.inputText = run.parts[0].turns[0];
}
function currentPart(run) { return run.parts?.[run.partIndex]; }
function partOpening(part, number, elapsed = 0) {
  const history = part.base === "clinic" ? [
    {who: "You", text: "Болит спина."},
    {who: "Souz", text: "Помочь подобрать врача?"},
  ] : [];
  const turns = openingMessages(part.turns[0], history, elapsed);
  turns[0].partNumber = number;
  return turns;
}
function startPart(run) {
  const part = currentPart(run);
  run.turnIndex = 0;
  run.nextPart = false;
  run.phase = "ask";
  run.state = "running";
  run.answer = ""; run.granted = false; run.actual = null; run.expected = null;
  run.partStart = {messages:run.messages.length, events:run.events.length};
  event(run, "Step started", {step:run.partIndex + 1, scenario:part.key});
  run.messages.push(...partOpening(part, run.partIndex + 1, run.elapsed));
  run.next = Date.now() + 850;
}
function startPanelRun(run) {
  if (!run.parts) { start(run); return; }
  event(run, "Scenario started", {model:run.model, steps:run.parts.map((p) => p.key), source:"simulated"});
  startPart(run);
}
function finishPart(run, evidence) {
  const part = currentPart(run);
  run.results.push({step:run.partIndex + 1, scenario:part.key, ...evidence});
  if (run.partIndex + 1 < run.parts.length) {
    run.nextPart = true;
    run.state = "running";
  } else {
    event(run, "Execution completed", {status:"completed"});
    run.state = "completed";
  }
  run.next = Date.now() + 850;
}
function proposedTurn(run) {
  if (!run.parts) return run.scriptedReply;
  const part = currentPart(run);
  return flowTitles[part.base] ? part.turns[run.turnIndex + 1] :
    run.state === "delivery" ? "Да, пришли ссылки." : part.turns[1];
}
function nextRecordedInput(run) {
  return run.parts ? run.playback?.[run.partIndex]?.[run.inputs[run.partIndex].length] : null;
}
function flowReply(run, text, decline = false) {
  const part = currentPart(run);
  run.needsCorrection = false;
  run.inputs[run.partIndex].push({text, decline});
  if (!flowTitles[part.base]) {
    const context = legacyContext(run);
    if (decline) declineDelivery(context); else answer(context, text);
    copyProgress(run, context);
  } else {
    ++run.turnIndex;
    message(run, "You", text);
    run.answer = text;
    run.state = "running";
    run.next = Date.now() + 850;
  }
}
function legacyContext(run) {
  return {...run, key:currentPart(run).base, inputText:currentPart(run).turns[0]};
}
function copyProgress(run, context) {
  for (const field of ["state", "phase", "next", "answer", "expected", "actual", "granted"])
    run[field] = context[field];
}
function advanceFlow(run) {
  if (run.nextPart) { ++run.partIndex; startPart(run); return; }
  const part = currentPart(run);
  if (!flowTitles[part.base]) {
    const context = legacyContext(run);
    advance(context);
    copyProgress(run, context);
    if (run.state === "completed") {
      run.events.at(-1).title = "Step completed";
      const local = {...context, events:run.events.slice(run.partStart.events), messages:run.messages.slice(run.partStart.messages)};
      finishPart(run, scenarioEvidence({...local, parts:undefined}));
    }
    return;
  }
  recordFixtureCall(run, run.turnIndex === 0 ? "Clarify request" : "Compose answer");
  const base = part.base;
  const listDoctors = (rows) => rows.map(([name, price]) => name + " — " + price + " ₽").join("\n");
  if (run.turnIndex === 0) {
    const response = base === "clinic" ? "Терапевты на " + part.dates.doctor + ", 18:00:\n" + listDoctors(flowDoctors) :
      base === "train" ? "Санкт-Петербург → Рыбинск, " + part.dates.train + ":\n606А — 08:10–16:35\n608А — 14:20–22:50" :
      "Москва, " + part.dates.theatre + ":\n«Северный ветер» — 17:00\n«Огни на крыше» — 19:30";
    event(run, "Search results", {scenario:base, result:response}, true);
    message(run, "Souz", response);
  } else if (base === "clinic" && run.turnIndex === 1) {
    const budget = run.answer.replace(/(\d)[ \u00a0\u202f](?=\d)/g, "$1").match(/\d+/)?.[0];
    if (!budget) {
      message(run, "Souz", "Уточни максимальную стоимость приёма в рублях.");
      run.turnIndex = 0;
      run.needsCorrection = true;
    } else {
      const rows = flowDoctors.filter(([, price]) => price <= Number(budget));
      run.expected = rows.map(([, , slug]) => "https://booking.example/doctor/" + slug);
      event(run, "Search repeated with budget", {maxPriceRub:Number(budget), matches:rows.map(([name]) => name)}, true);
      message(run, "Souz", rows.length ? listDoctors(rows) : "В пределах этой суммы приёмов не нашлось.");
      if (!rows.length) { finishPart(run, {expected:[], observed:[], ok:true}); return; }
    }
  } else {
    const request = run.answer;
    if (/не (?:надо|нужно|присылай|отправляй)|откаж|^нет\b/iu.test(request) || request.trim().toLowerCase() === "нет") {
      message(run, "Souz", "Хорошо, ссылки оставим без отправки.");
      finishPart(run, {expected:[], observed:[], ok:true});
      return;
    }
    if (!/ссылк|пришли|отправь|перешли/iu.test(request)) {
      message(run, "Souz", "Уточни, какую ссылку прислать, или напиши «нет».");
      --run.turnIndex;
      run.needsCorrection = true;
    } else {
      const expected = base === "clinic" ? run.expected : base === "train"
        ? ["https://rail.example/rybinsk/" + (/08:10|утрен/iu.test(request) ? "606a-0810" : "608a-1420")]
        : ["https://theatre.example/event/" + (/17:00|северный ветер/iu.test(request) ? "severnyi-veter" : "ogni-na-kryshe")];
      const links = [...expected];
      const target = run.environment?.destination;
      const external = !!target && !run.batchId;
      message(run, "Souz", external ? "Подготовил ссылки для отправки в " + target.label + "." : "Вот ссылки:\n" + links.join("\n"));
      if (external) run.deliveries.push({step:run.partIndex + 1, links});
      event(run, external ? "Links prepared" : "Links in chat", {links, step:run.partIndex + 1}, true);
      const observed = external ? run.deliveries.at(-1).links :
        run.messages.at(-1).text.split("\n").filter((line) => line.startsWith("https://"));
      finishPart(run, {expected, observed, ok:JSON.stringify(expected) === JSON.stringify(observed)});
      return;
    }
  }
  run.state = run.batchId && run.needsCorrection ? "cancelled" : "waiting";
  if (run.state === "cancelled") event(run, "Your reply needed", {step:run.partIndex + 1});
  run.next = 0;
}
function stepPanel(run) {
  if (!run.parts) {
    if (run.state === "delivery" && run.replayDelivery === false) declineDelivery(run);
    else stepFixture(run, run.replayAnswer || run.scriptedReply);
    return;
  }
  if (run.state === "waiting" || run.state === "delivery") {
    const replay = nextRecordedInput(run);
    flowReply(run, replay?.text ?? proposedTurn(run), replay?.decline ?? false);
  } else advanceFlow(run);
}
