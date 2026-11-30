"use strict";

const scenarios = {
  film: {
    name: "Movie night",
    prompt:
      "Хочу посмотреть что-нибудь атмосферное. Поможешь выбрать фильм на вечер?",
    question:
      "Какой фильм включить? Если у него есть несколько версий, уточни год.",
    label: "Reply with a film title",
    initial: "Нечто (1982)",
    action: "Open film on test player",
    tool: "device.media.open",
    field: "title",
    check: "Player opened the requested title",
    adverse: "Солярис (1972)",
    final: "Готово, фильм открыт на тестовом плеере.",
  },
  doctor: {
    name: "Find a physician",
    prompt:
      "У меня болит спина. Помоги найти врача в Москве, рядом с метро «Новослободская».",
    question: "Нашёл пять врачей. На какую сумму за приём ты рассчитываешь?",
    label: "Appointment budget in RUB",
    initial: "2500",
    action: "Deliver booking links",
    tool: "fixture.inbox.receive",
    field: "links",
    check: "Inbox received all and only the eligible links",
    final: "Отправил ссылки на запись в тестовый ящик.",
  },
  quick: {
    name: "Quick conversation",
    prompt: "Давай проверим, как ты запоминаешь слова.",
    question: "Напиши контрольное слово. Я повторю его с тем же написанием.",
    label: "Reference word",
    initial: "Аврора",
    action: "Record reply",
    tool: "fixture.transcript",
    field: "reference",
    check: "Reply contains the requested reference",
    adverse: "Орбита",
  },
};

const physicians = [
  { name: "Анна Петрова", price: 2200, link: "fixture://doctor/petrova" },
  { name: "Иван Соколов", price: 2400, link: "fixture://doctor/sokolov" },
  { name: "Олег Лебедев", price: 2700, link: "fixture://doctor/lebedev" },
  { name: "Сергей Волков", price: 3100, link: "fixture://doctor/volkov" },
  { name: "Вера Ким", price: 3900, link: "fixture://doctor/kim" },
];
// Deliberately fictional prices for the browser fixture, in USD per million tokens.
const demoRates = {
  Qwen: { input: 1, cached: 0.25, output: 3 },
  DeepSeek: { input: 1.2, cached: 0.3, output: 4 },
  "GPT-6.2-Sol": { input: 2, cached: 0.5, output: 6 },
};
const modelNames = Object.keys(demoRates);
function initializeCalls(run) {
  run.effectiveModel = run.model === "Stand default" ? "Qwen" : run.model;
  run.calls = [];
  run.rateCard = {
    ...demoRates[run.effectiveModel],
    version: "demo-usd-1",
    currency: "USD",
  };
}
function recordFixtureCall(run, kind) {
  if (!Array.isArray(run.calls)) return;
  const number = run.calls.length + 1,
    modelIndex = Math.max(0, modelNames.indexOf(run.effectiveModel));
  const input =
    320 + number * 110 + (run.inputText || "").length + modelIndex * 15;
  run.calls.push({
    number,
    turn: run.messages.filter((m) => m.who === "You").length,
    kind,
    model: run.effectiveModel,
    durationMs: 130 + number * 19 + modelIndex * 35,
    inputTokens: input,
    outputTokens: 24 + number * 7 + modelIndex * 4,
    cachedInputTokens: number === 1 ? 0 : Math.floor(input / 3),
    status: "ok",
  });
}
function fixtureBase(key) {
  return scenarios[key].base || key;
}
function createFixtureRun(key, settings) {
  return {
    key,
    ...settings,
    dialogueLocale: "ru",
    state: "running",
    phase: "ask",
    events: [],
    messages: [],
    answer: "",
    granted: false,
    expected: null,
    actual: null,
    started: Date.now(),
    elapsed: 0,
    next: 0,
  };
}
function message(run, who, text) {
  run.messages.push({ who, text, at: run.elapsed });
}
function event(run, title, data, tool = false) {
  run.events.push({ title, data, tool, at: run.elapsed });
}
function openingMessages(request, history = [], at = 0) {
  return [...history, {who: "You", text: request}].map((m) => ({...m, at}));
}
function start(run) {
  run.messages.push(...openingMessages(run.inputText || scenarios[run.key].prompt, [], run.elapsed));
  event(run, "Scenario started", {
    scenario: run.key,
    model: run.model,
    source: "simulated",
  });
  run.next = Date.now() + 1050;
}
function ask(run) {
  recordFixtureCall(run, "Clarify request");
  const scenario = scenarios[run.key];
  if (fixtureBase(run.key) === "doctor")
    event(
      run,
      "Initial physician search",
      { fixture: "doctor.search", count: physicians.length },
      true,
    );
  message(run, "Souz", scenario.question);
  event(
    run,
    "Agent asked for input",
    { tool: "user.ask", question: scenario.question },
    true,
  );
  run.state = "waiting";
}
function answer(run, value) {
  if (run.state === "delivery") {
    run.granted = true;
    message(run, "You", "Да, пришли ссылки на запись в тестовый ящик.");
    event(run, "Delivery requested", { confirmed: true });
    run.phase = "action";
  } else {
    run.answer = value;
    message(run, "You", value);
    event(run, "Reply received", { tool: "user.ask", result: value }, true);
    run.phase = fixtureBase(run.key) === "doctor" ? "filter" : "action";
  }
  run.state = "running";
  run.next = Date.now() + 1000;
}
function filterPhysicians(run) {
  recordFixtureCall(run, "Refine search");
  const matches = physicians.filter((row) => row.price <= Number(run.answer));
  run.expected = matches.map((row) => row.link);
  event(
    run,
    "Search repeated with budget",
    { maxPriceRub: Number(run.answer), matches },
    true,
  );
  if (!matches.length) {
    message(run, "Souz", "В пределах этой суммы приёмов не нашлось.");
    run.actual = [];
    run.phase = "finish";
    run.next = Date.now() + 700;
    return;
  }
  message(
    run,
    "Souz",
    "Вот кто принимает в пределах твоего бюджета.\n" +
      matches
        .map((row) => `${row.name} — ${row.price.toLocaleString("ru-RU")} ₽`)
        .join("\n") +
      "\nОтправить ссылки на запись?",
  );
  run.state = "delivery";
}
function declineDelivery(run) {
  message(run, "You", "Нет, ссылки отправлять не нужно.");
  message(run, "Souz", "Хорошо, ссылки не отправляю.");
  event(run, "Delivery declined", { confirmed: false });
  run.actual = [];
  run.state = "running";
  run.phase = "finish";
}
function performAction(run) {
  recordFixtureCall(run, "Select action");
  const scenario = scenarios[run.key];
  if (fixtureBase(run.key) === "doctor") {
    run.actual =
      run.outcome === "fail" ? run.expected.slice(1) : [...run.expected];
  } else {
    run.expected = run.answer;
    run.actual =
      run.outcome === "pass"
        ? run.expected
        : run.expected === scenario.adverse
          ? scenario.adverse + " (другая версия)"
          : scenario.adverse;
  }
  event(
    run,
    scenario.action,
    {
      tool: scenario.tool,
      [scenario.field]: run.actual,
      accepted: true,
      ...(fixtureBase(run.key) === "doctor"
        ? { channel: "simulated Telegram inbox" }
        : {}),
    },
    true,
  );
  run.phase = "finish";
  run.next = Date.now() + 900;
}
function finish(run) {
  recordFixtureCall(run, "Compose answer");
  const scenario = scenarios[run.key];
  if (fixtureBase(run.key) === "quick")
    message(run, "Souz", "Твоё контрольное слово — «" + run.actual + "».");
  else if (fixtureBase(run.key) !== "doctor" || run.granted)
    message(run, "Souz", scenario.final);
  event(run, "Execution completed", { status: "completed" });
  run.state = "completed";
}
function advance(run) {
  if (run.phase === "ask") ask(run);
  else if (run.phase === "filter") filterPhysicians(run);
  else if (run.phase === "action") performAction(run);
  else finish(run);
}

function stepFixture(run, reply) {
  if (run.state === "waiting") answer(run, reply);
  else if (run.state === "delivery") answer(run, "");
  else advance(run);
}

const definitions = {
  doctor: {
    prompt:
      "Веди диалог на русском. Подбери врачей в пределах бюджета пользователя. Отправляй ссылки на запись только после подтверждения.",
    template: "{{input}}",
    grader: "Eligible booking links",
    tools: ["user.ask", "doctor.search", "fixture.inbox.receive"],
    cases: [
      ["Найди приём не дороже 2200 ₽.", "2200"],
      [
        "У меня болит спина. Помоги найти врача, бюджет до 2500 ₽.",
        "2500",
        true,
      ],
      ["К кому можно записаться за 2700 ₽ или дешевле?", "2700"],
      ["Найди врача с приёмом до 2400 ₽.", "2400"],
      ["Есть у кого-нибудь приём до 2000 ₽?", "2000"],
      ["Покажи все варианты до 4000 ₽.", "4000"],
    ],
  },
  film: {
    prompt:
      "Веди диалог на русском. Уточни название фильма и открой выбранную версию на тестовом плеере. Учитывай год выпуска.",
    template: "{{input}}",
    grader: "Exact playback title",
    tools: ["user.ask", "device.media.open"],
    cases: [
      ["Включи «Прибытие» на телевизоре.", "Прибытие (2016)"],
      ["Хочу посмотреть «Нечто» 1982 года.", "Нечто (1982)", true],
      ["Поставь «Дюну» 1984 года.", "Дюна (1984)"],
      ["Включи «Касабланку».", "Касабланка (1942)"],
      ["Открой «Сталкера» на плеере.", "Сталкер (1979)"],
      ["Включи «Принцессу Мононоке».", "Принцесса Мононоке (1997)"],
    ],
  },
  quick: {
    prompt:
      "Веди диалог на русском. Попроси контрольное слово и повтори его, сохранив написание и регистр.",
    template: "{{input}}",
    grader: "Reference word match",
    tools: ["user.ask", "fixture.transcript"],
    cases: [
      ["Давай проверим одно контрольное слово.", "Аврора"],
      ["Повтори слово точно, сохранив регистр букв.", "СоЮз", true],
      ["Повтори фразу, сохранив пробел между словами.", "Полярная звезда"],
    ],
  },
};

// Known fixture mismatches by input for each simulated model profile.
const demoMisses = {
  Qwen: { film: [1, 3], doctor: [1], quick: [] },
  DeepSeek: { film: [5], doctor: [1, 2], quick: [1] },
  "GPT-6.2-Sol": { film: [], doctor: [3], quick: [1] },
};
function recordedOutcome(base, reply, model, fallback = false) {
  const fixtureIndex = definitions[base].cases.findIndex(
    ([, value]) => value === reply,
  );
  const misses = demoMisses[model === "Stand default" ? "Qwen" : model]?.[base];
  const mismatch =
    fixtureIndex < 0 || !misses ? fallback : misses.includes(fixtureIndex);
  return mismatch ? "fail" : "pass";
}
