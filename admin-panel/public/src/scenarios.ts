import { scenarios, type ScenarioKey, type Summary } from "./runs.ts";
import { t } from "./locale.ts";

export function reviewName(key:ScenarioKey) {
  return t(scenarios[key].name);
}

export function runName(run:Summary | {manual:true}) {
  return run.manual ? t("Chat") : reviewName(run.key);
}

export function scenarioTurns(key:ScenarioKey, at = Date.now()) {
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
