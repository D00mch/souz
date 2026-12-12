"use strict";

const settingsPrefix = "souz.review.v1." + demoActor + ".settings.";
const defaultModel = "Stand default";
const defaultEnvironment = { bundle: null, mcp: "standard" };
const modelPicker = document.querySelector("#workspace-model");
const mcpPicker = document.querySelector("#workspace-mcp");
const bundleFile = document.querySelector("#workspace-file");
const bundleError = document.querySelector("#bundle-error");
const settingsView = document.querySelector("#view-settings");
const interfaceLanguageButtons = settingsView.querySelectorAll("[data-lang]");
const settingsCategoryButtons = [...document.querySelectorAll("#settings-menu [data-settings-section]")];
const settingsPanels = settingsView.querySelectorAll("[data-settings-panel]");
const settingsCategoryPreference = liveOwner ? "souz.panel.settingsSection" : settingsPrefix + "section";
const settings = {
  model: defaultModel,
  ...defaultEnvironment,
  language: null,
};

function readSetting(field) {
  const value = preference("localStorage", settingsPrefix + field);
  switch (field) {
    case "model": return modelNames.includes(value) ? value : defaultModel;
    case "mcp": return value === "isolated" ? value : "standard";
    case "bundle": return value && /\.zip$/i.test(value) ? value : null;
    case "language": return ["en", "ru"].includes(value) ? value : null;
  }
}
for (const field of Object.keys(settings)) settings[field] = readSetting(field);
for (const model of modelNames) modelPicker.add(new Option(model, model));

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

function saveSetting(field, value) {
  settings[field] = value;
  const key = settingsPrefix + field;
  try {
    if (value === null) localStorage.removeItem(key);
    else localStorage.setItem(key, value);
  } catch {
    document.querySelector("#workspace-note").hidden = false;
  }
}

function showSettings() {
  if (liveOwner) {
    renderLiveSettingsLabels();
    return;
  }
  const other = demoActor === "alex" ? "sam" : "alex";
  document.querySelector("#profile-name").textContent = demoActor === "alex" ? "Alex" : "Sam";
  const link = document.querySelector("#other-profile");
  const url = new URL(location.href);
  url.searchParams.set("profile", other);
  url.searchParams.set("lang", language);
  url.hash = "";
  link.href = url.href;
  link.textContent = t(other === "alex" ? "Open Alex in a new tab" : "Open Sam in a new tab");
  modelPicker.value = settings.model;
  mcpPicker.value = settings.mcp;
  syncWorkspaceSelects(settingsView);
  document.querySelector("#workspace-bundle-name").textContent = settings.bundle ?? t("Starter bundle");
  document.querySelector("#workspace-reset").hidden = !settings.bundle;
}

function displayRunSettings(run) {
  const resolved = run.model === defaultModel && run.effectiveModel ? " (" + modelLabel(run.effectiveModel) + ")" : "";
  const scenario = document.querySelector("#run-scenario");
  scenario.hidden = scenario.previousElementSibling.hidden = !!run.manual;
  if (!run.manual) scenario.textContent = runName(run) +
    (run.scenarioCopy ? " · v" + run.scenarioCopy.revision : "");
  document.querySelector("#run-model").textContent = modelLabel(run.model) + resolved;
  const env = run.environment;
  document.querySelector("#run-owner-row").hidden = !run.live;
  document.querySelector("#run-owner").hidden = !run.live;
  if (run.live) document.querySelector("#run-owner").textContent = run.ownerLabel || run.owner;
  const chatId = document.querySelector("#run-chat-id");
  chatId.hidden = chatId.previousElementSibling.hidden = !run.manual || !run.chatId;
  chatId.textContent = run.chatId ?? "";
  for (const id of ["run-bundle", "run-mcp", "run-destination"]) {
    const field = document.getElementById(id);
    field.hidden = field.previousElementSibling.hidden = !!run.live;
  }
  document.querySelector("#run-destination").textContent = env?.destination?.label || (run.parts ? t("This chat") : "—");
  const missing = t("Legacy settings unavailable");
  document.querySelector("#run-bundle").textContent = env ? (env.bundle ?? t("Starter bundle")) : missing;
  document.querySelector("#run-mcp").textContent = env
    ? t(env.mcp === "isolated" ? "Isolated fixtures" : "Stand fixtures")
    : missing;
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

modelPicker.onchange = () => {
  if (!liveOwner) saveSetting("model", modelPicker.value);
};
mcpPicker.onchange = () => saveSetting("mcp", mcpPicker.value);
document.querySelector("#workspace-choose").onclick = () => bundleFile.click();
bundleFile.onchange = () => {
  const name = bundleFile.files[0]?.name;
  bundleFile.value = "";
  if (!name) return;
  bundleError.hidden = /\.zip$/i.test(name);
  if (!bundleError.hidden) return;
  saveSetting("bundle", name);
  showSettings();
};
document.querySelector("#workspace-reset").onclick = () => {
  saveSetting("bundle", null);
  bundleError.hidden = true;
  showSettings();
  document.querySelector("#workspace-choose").focus();
};
for (const button of interfaceLanguageButtons) {
  button.onclick = () => {
    const next = button.dataset.lang;
    if (liveOwner) {
      changeInterfaceLanguage(next);
      return;
    }
    saveSetting("language", next);
    setReviewLanguage(next);
  };
}
window.addEventListener("storage", (e) => {
  if (liveOwner || e.storageArea !== localStorage) return;
  if (e.key !== null && !e.key.startsWith(settingsPrefix)) return;
  for (const field of Object.keys(settings)) {
    const key = settingsPrefix + field;
    if (e.key === null || e.key === key) settings[field] = readSetting(field);
  }
  if (settings.language && settings.language !== language) setReviewLanguage(settings.language);
  else if (!settingsView.hidden) showSettings();
});
