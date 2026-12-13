import { preference, remember, reviewStoragePrefix } from "./context.ts";
import { element } from "./dom.ts";
import { isTerminal, threadStatusLabels, type Run } from "./runs.ts";
import { t, locale, modelLabel } from "./locale.ts";
import { runName } from "./scenarios.ts";

export const providerNames:Record<string,string> = {openai:"OpenAI", anthropic:"Anthropic", qwen:"Qwen", ai_tunnel:"AI Tunnel"};
export const settingsPrefix = reviewStoragePrefix + "settings.";
export const modelPicker = element<HTMLSelectElement>("#workspace-model");
export const settingsView = element("#view-settings");
export const interfaceLanguageButtons = settingsView.querySelectorAll<HTMLButtonElement>("[data-lang]");
export const settingsCategoryButtons = [...document.querySelectorAll<HTMLButtonElement>("#settings-menu [data-settings-section]")];
const settingsPanels = settingsView.querySelectorAll<HTMLElement>("[data-settings-panel]");
const settingsCategoryPreference = "souz.panel.settingsSection";
const interfaceLanguageKey = settingsPrefix + "language";
export let savedInterfaceLanguage = preference("localStorage", interfaceLanguageKey);
if (savedInterfaceLanguage !== "en" && savedInterfaceLanguage !== "ru") savedInterfaceLanguage = null;

export function showSettingsCategory(section:string, rememberChoice = false) {
  if (rememberChoice) remember("sessionStorage", settingsCategoryPreference, section);
  for (const button of settingsCategoryButtons)
    button.setAttribute("aria-pressed", String(button.dataset.settingsSection === section));
  for (const panel of settingsPanels) panel.hidden = panel.dataset.settingsPanel !== section;
}

for (const button of settingsCategoryButtons)
  button.addEventListener("click", () => showSettingsCategory(button.dataset.settingsSection!, true));
export function restoreSettingsCategory() {
  const saved = preference("sessionStorage", settingsCategoryPreference);
  settingsCategoryButtons.find((button) => !button.hidden && button.dataset.settingsSection === saved)?.click();
}

export function saveInterfaceLanguage(value:string) {
  savedInterfaceLanguage = value;
  try {
    localStorage.setItem(interfaceLanguageKey, value);
  } catch {
    element("#workspace-note").hidden = false;
  }
}

export function displayRunSettings(run:Run) {
  const scenario = element("#run-scenario");
  scenario.hidden = !!run.manual;
  scenario.previousElementSibling?.toggleAttribute("hidden", scenario.hidden);
  if (!run.manual) scenario.textContent = runName(run);
  element("#run-model").textContent = modelLabel(run.model);
  element("#run-owner").textContent = run.ownerLabel || run.owner;
  const chatId = element("#run-chat-id");
  chatId.hidden = !run.manual || !run.chatId;
  chatId.previousElementSibling?.toggleAttribute("hidden", chatId.hidden);
  chatId.textContent = run.chatId ?? "";
  const completed = run.executions?.at(-1);
  const active = run.pendingTurn?.executionId && !isTerminal(run);
  const execution = active ? run.pendingTurn?.threadStatus : completed;
  const userSettings = run.manual && run.latestUserSettings;
  element("#run-user-settings").hidden = !userSettings;
  if (userSettings) {
    const {temperature, systemPrompt, enabledTools, mcp} = userSettings;
    element("#run-user-temperature").textContent = temperature?.toLocaleString(locale()) ?? "—";
    element("#run-user-prompt").textContent = systemPrompt || t("No custom prompt");
    element("#run-user-tools").textContent = enabledTools?.join(", ") || "—";
    element("#run-user-mcp").textContent = mcp?.map(({name, enabled}) =>
      name + " · " + t(enabled ? "On" : "Off")).join(", ") || t("No MCP servers.");
  }
  element("#run-execution").hidden = !execution;
  if (!execution) return;
  const stamp = (value?:string|null) => value ? new Date(value).toLocaleString(locale(), {dateStyle:"short", timeStyle:"medium"}) : "—";
  element("#run-execution-status").textContent = t(threadStatusLabels[execution.status] ?? execution.status);
  element("#run-execution-id").textContent = "threadId" in execution ? execution.threadId : execution.id;
  const model = "threadId" in execution ? undefined : execution.model;
  const actualModel = element("#run-execution-model");
  actualModel.hidden = !model || model === run.model;
  actualModel.previousElementSibling?.toggleAttribute("hidden", actualModel.hidden);
  actualModel.textContent = model && !actualModel.hidden ? modelLabel(model) : "";
  const provider = "threadId" in execution ? undefined : execution.provider;
  element("#run-execution-provider").textContent = provider ? providerNames[provider.toLowerCase()] ?? provider : "—";
  element("#run-execution-started").textContent = stamp(execution.startedAt);
  element("#run-execution-finished").textContent = stamp(execution.finishedAt);
}
