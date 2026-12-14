import type { Run, ScenarioRun } from "./runs.ts";

export function scenarioOpening(at = Date.now()) {
  const today = new Intl.DateTimeFormat("sv-SE", {timeZone:"Europe/Moscow", year:"numeric", month:"2-digit", day:"2-digit"}).format(at);
  const utc = new Date(today + "T00:00:00Z");
  const daysUntilWednesday = (3 - utc.getUTCDay() + 7) % 7 || 7;
  const date = new Date(+utc + (daysUntilWednesday + 2) * 86_400_000).toISOString().slice(0, 10);
  return "Покажи два тестовых поезда из Санкт-Петербурга в Рыбинск на " + date +
    ". Используй инструмент demo.trains с операцией schedule.";
}

export function proposedTurn(run:ScenarioRun) {
  switch (run.executions?.length) {
    case 1: return "Какой из этих поездов отправляется после полудня?";
    case 2: return run.key === "demo-trains-error"
      ? "Проверь, есть ли места на этот поезд. Используй demo.trains с операцией availability и той же датой."
      : "Назови только номер этого поезда и время отправления.";
  }
}

export function scriptedReply(run:Run) {
  if (run.manual || run.state !== "waiting" || !run.executions?.length) return;
  return run.recordedReplies?.[run.executions.length - 1] ?? (run.autoReply ? proposedTurn(run) : undefined);
}
