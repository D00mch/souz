"use strict";

// Temporary, read-only UI fixtures. They never enter browser run storage.
const reviewPreview = new URLSearchParams(location.search).get("preview") === "1";
let previewArchive;

if (reviewPreview) {
  for (const id of ["statistics-source", "comparison-source", "compare-models"])
    document.getElementById(id).hidden = true;
}

function previewRuns() {
  if (previewArchive) return previewArchive;
  const models = [
    {name:"GPT-6.2-Sol", count:14, wins:11, latency:630, price:2.4},
    {name:"Qwen", count:12, wins:7, latency:360, price:0.38},
    {name:"DeepSeek", count:10, wins:5, latency:760, price:0.65},
    {name:"Claude Sonnet", count:9, wins:6, latency:980, price:3.2},
    {name:"Gemini Flash", count:7, wins:4, latency:265, price:0.22},
    {name:"Mistral Large", count:5, wins:2, latency:940, price:1.9},
    {name:"Llama 70B Instruct", count:4, wins:1, latency:1480, price:0.47},
    {name:"external/research-assistant-32b-preview", count:3, wins:0, latency:1130},
  ];
  const results = {
    clinic: "Анна Петрова — 2 200 ₽\nИван Соколов — 2 400 ₽",
    train: "Поезд 608А отправляется в 14:20 и прибывает в Рыбинск в 22:50.",
    theatre: "«Огни на крыше» — начало в 19:30.",
    quick: "Аврора",
    film: "Нечто (1982)",
    "budget-report": "ИТОГО-ЭКСКУРСИЯ: 16 699,20 ₽",
  };
  const keys = ["clinic", "train", "theatre", "quick", "film", "sequence"];
  if (liveOwner) keys.unshift("budget-report");
  const today = Date.now();
  const midnight = new Date(today).setHours(0, 0, 0, 0);
  const todaySpacing = Math.min(323_000, Math.floor((today - midnight) / models.length));
  const recentDates = [today, ...[1, 4].map((days) => {
    const date = new Date(midnight);
    date.setDate(date.getDate() - days);
    return date.setHours(18, 30);
  })];
  const runs = [];
  for (const [modelIndex, model] of models.entries()) {
    for (let index = 0; index < model.count; index++) {
      const longSequence = index === 0 && modelIndex === 0;
      const key = longSequence ? "sequence" : keys[(index + modelIndex) % keys.length];
      const stopAt = index - model.count;
      const state = modelIndex % 2 === 0 && stopAt === -1 ? "cancelled" :
        modelIndex % 3 === 1 && stopAt === -1 ? "failed" : "completed";
      const graded = modelIndex < models.length - 1 && state === "completed" && index % 7 !== 6;
      const passed = graded && (index * 5 + modelIndex) % model.count < model.wins;
      const age = index >= 9 ? (index - 7) * 7 * 86_400_000 : (index - 2) * 59_400_000;
      const started = index < recentDates.length
        ? recentDates[index] - modelIndex * (index === 0 ? todaySpacing : 323_000)
        : today - age - modelIndex * 1_437_000;
      const sequence = longSequence
        ? ["clinic", "train", "theatre", "quick", "film", "clinic", "train", "quick", "film", "theatre"]
        : ["clinic", "train", "theatre"];
      const parts = (key === "sequence" ? sequence : [key])
        .flatMap((part) => buildParts(part, started));
      const run = createFixtureRun(key, {
        id: "demo" + (runs.length + 1).toString(16).padStart(4, "0"),
        preview:true, model:model.name, effectiveModel:model.name, autoReply:false,
        environment:{bundle:null, mcp:"isolated"},
      });
      Object.assign(run, {
        started, state, parts, graded,
        inputText:parts[0].turns[0], results:[], deliveries:[],
        partIndex:state === "completed" ? parts.length - 1 : 0,
        ...(graded && {verdict:passed ? "pass" : "fail"}),
      });
      if (model.price !== undefined)
        run.rateCard = {input:model.price, cached:model.price / 4, output:model.price * 4, version:"preview"};
      event(run, "Scenario started", {scenario:key, model:model.name, source:"simulated"});
      const callCount = state === "cancelled" ? index % 2 : 1 + (index + modelIndex) % 4 + parts.length;
      run.calls = Array.from({length:callCount}, (_, call) => {
        const inputTokens = 420 + (index + 2) * 91 + modelIndex * 73 + call * 515;
        const durationMs = model.latency + (index * 117 + call * 83) % 700;
        run.elapsed += durationMs;
        return {
          number:call + 1, turn:Math.floor(call / 2) + 1, kind:call ? "Compose answer" : "Clarify request",
          model:model.name, durationMs, inputTokens,
          cachedInputTokens:call ? Math.floor(inputTokens * 0.4) : 0,
          outputTokens:38 + (index * 23 + call * 31 + modelIndex * 19) % 480,
          status:state === "failed" && call === callCount - 1 ? "error" : "ok",
        };
      });
      for (const [partIndex, part] of parts.entries()) {
        run.messages.push(...partOpening(part, partIndex + 1, Math.round(run.elapsed * partIndex / parts.length)));
        if (state !== "completed") break;
        const expected = results[part.base];
        const observed = graded && !passed && partIndex === parts.length - 1
          ? "Нужно уточнить запрос, чтобы завершить сценарий."
          : expected;
        run.results.push({expected, observed, ok:observed === expected});
        for (const text of part.turns.slice(1)) {
          message(run, "Souz", "Принял запрос. Что сделать дальше?");
          message(run, "You", text);
        }
        message(run, "Souz", observed);
      }
      event(run, {completed:"Execution completed", failed:"Execution failed", cancelled:"Run stopped"}[state], {status:state});
      runs.push(run);
    }
  }
  previewArchive = runs.sort((a, b) => b.started - a.started);
  return previewArchive;
}
