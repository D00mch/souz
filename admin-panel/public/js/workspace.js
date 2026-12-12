"use strict";

const settingsPrefix = reviewStoragePrefix + "settings.";
const modelPicker = document.querySelector("#workspace-model");
const settingsView = document.querySelector("#view-settings");
const interfaceLanguageButtons = settingsView.querySelectorAll("[data-lang]");
const settingsCategoryButtons = [...document.querySelectorAll("#settings-menu [data-settings-section]")];
const settingsPanels = settingsView.querySelectorAll("[data-settings-panel]");
const settingsCategoryPreference = "souz.panel.settingsSection";
const interfaceLanguageKey = settingsPrefix + "language";
let savedInterfaceLanguage = preference("localStorage", interfaceLanguageKey);
if (savedInterfaceLanguage !== "en" && savedInterfaceLanguage !== "ru") savedInterfaceLanguage = null;

function showSettingsCategory(section, rememberChoice = false) {
  if (rememberChoice) remember("sessionStorage", settingsCategoryPreference, section);
  for (const button of settingsCategoryButtons)
    button.setAttribute("aria-pressed", String(button.dataset.settingsSection === section));
  for (const panel of settingsPanels) panel.hidden = panel.dataset.settingsPanel !== section;
}

for (const button of settingsCategoryButtons)
  button.addEventListener("click", () => showSettingsCategory(button.dataset.settingsSection, true));
document.addEventListener("DOMContentLoaded", () => {
  const saved = preference("sessionStorage", settingsCategoryPreference);
  settingsCategoryButtons.find((button) => !button.hidden && button.dataset.settingsSection === saved)?.click();
});

function saveInterfaceLanguage(value) {
  savedInterfaceLanguage = value;
  try {
    localStorage.setItem(interfaceLanguageKey, value);
  } catch {
    document.querySelector("#workspace-note").hidden = false;
  }
}

function displayRunSettings(run) {
  const scenario = document.querySelector("#run-scenario");
  scenario.hidden = scenario.previousElementSibling.hidden = !!run.manual;
  if (!run.manual) scenario.textContent = runName(run);
  document.querySelector("#run-model").textContent = modelLabel(run.model);
  document.querySelector("#run-owner").textContent = run.ownerLabel || run.owner;
  const chatId = document.querySelector("#run-chat-id");
  chatId.hidden = chatId.previousElementSibling.hidden = !run.manual || !run.chatId;
  chatId.textContent = run.chatId ?? "";
  const completed = run.executions?.at(-1);
  const active = run.pendingTurn?.executionId && !isTerminal(run);
  const execution = active ? run.pendingTurn.threadStatus : completed;
  const userSettings = run.manual && run.latestUserSettings;
  document.querySelector("#run-user-settings").hidden = !userSettings;
  if (userSettings) {
    const {temperature, systemPrompt, enabledTools, mcp} = userSettings;
    document.querySelector("#run-user-temperature").textContent = temperature?.toLocaleString(locale()) ?? "—";
    document.querySelector("#run-user-prompt").textContent = systemPrompt || t("No custom prompt");
    document.querySelector("#run-user-tools").textContent = enabledTools?.join(", ") || "—";
    document.querySelector("#run-user-mcp").textContent = mcp?.map(({name, enabled}) =>
      name + " · " + t(enabled ? "On" : "Off")).join(", ") || t("No MCP servers.");
  }
  document.querySelector("#run-execution").hidden = !execution;
  if (!execution) return;
  const stamp = (value) => value ? new Date(value).toLocaleString(locale(), {dateStyle:"short", timeStyle:"medium"}) : "—";
  document.querySelector("#run-execution-status").textContent = t(threadStatusLabels[execution.status] ?? execution.status);
  document.querySelector("#run-execution-id").textContent = execution.threadId ?? execution.id ?? "—";
  const actualModel = document.querySelector("#run-execution-model");
  actualModel.hidden = actualModel.previousElementSibling.hidden = !execution.model || execution.model === run.model;
  actualModel.textContent = actualModel.hidden ? "" : modelLabel(execution.model);
  const provider = execution.provider;
  document.querySelector("#run-execution-provider").textContent = provider ? providerNames[provider.toLowerCase()] ?? provider : "—";
  document.querySelector("#run-execution-started").textContent = stamp(execution.startedAt);
  document.querySelector("#run-execution-finished").textContent = stamp(execution.finishedAt);
}

for (const button of interfaceLanguageButtons)
  button.onclick = () => changeInterfaceLanguage(button.dataset.lang);
