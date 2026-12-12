"use strict";

const liveDemoScenarios = {
  "demo-trains-success": {name:"Test scenario — success", expected:"DEMO-202 · 14:20"},
  "demo-trains-error": {name:"Test scenario — error", expected:"The test ticket service is unavailable."},
};

function availableScenarioKeys() {
  return Object.keys(liveDemoScenarios);
}

function reviewName(key) {
  return t(liveDemoScenarios[key].name);
}

function runName(run) {
  return run.manual ? t("Chat") : reviewName(run.key);
}

function scenarioTurns(key, at = Date.now()) {
  const today = new Intl.DateTimeFormat("sv-SE", {timeZone:"Europe/Moscow", year:"numeric", month:"2-digit", day:"2-digit"}).format(at);
  const utc = new Date(today + "T00:00:00Z");
  const daysUntilWednesday = (3 - utc.getUTCDay() + 7) % 7 || 7;
  const date = new Date(+utc + (daysUntilWednesday + 2) * 86_400_000).toISOString().slice(0, 10);
  return [
    "Покажи два тестовых поезда из Санкт-Петербурга в Рыбинск на " + date +
      ". Используй инструмент demo.trains с операцией schedule.",
    "Какой из этих поездов отправляется после полудня?",
    key === "demo-trains-error"
      ? "Проверь, есть ли места на этот поезд. Используй demo.trains с операцией availability и той же датой."
      : "Назови только номер этого поезда и время отправления.",
  ];
}

function proposedTurn(run) {
  return run.parts[0].turns[run.turnIndex + 1];
}

function nextRecordedInput(run) {
  return run.playback?.[0]?.[run.inputs[0].length];
}

function message(run, who, text) {
  run.messages.push({who, text, at:run.elapsed});
}
