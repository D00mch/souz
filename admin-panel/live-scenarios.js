"use strict";

let liveBootstrap;
let liveProblem = "";
const advancingRuns = new Set();
const testerSelect = document.querySelector("#tester-select");
const testerStatus = document.querySelector("#tester-status");
const settingsFooter = document.querySelector("#settings-footer");
const settingsSave = document.querySelector("#settings-save");
const settingsReset = document.querySelector("#settings-reset");
const settingsStatus = document.querySelector("#settings-status");
const settingsForms = [...document.querySelectorAll("[data-live-preferences]")];
const toolForm = document.querySelector("#settings-tools");
const toolList = document.querySelector("#tool-list");
const skillsForm = document.querySelector("#settings-skills");
const skillList = document.querySelector("#skill-list");
const mcpForm = document.querySelector("#settings-mcp");
const mcpList = document.querySelector("#mcp-list");
const mcpTemplate = document.querySelector("#mcp-server-template");
const mcpAdd = document.querySelector("#mcp-add");
const timeZonePicker = document.querySelector("#tester-zone");
const messagesForm = document.querySelector("#settings-messages");
const featureFields = messagesForm.querySelectorAll("[data-server-feature]");
const featureNotice = document.querySelector("#messages-feature-note");
const serverFeaturePreferences = new Map();
const featurePreferenceKey = (name) => settingsPrefix + "feature." + name;
const providerForm = document.querySelector("#provider-key-form");
const providerOptions = document.querySelector("#provider-options");
const editingProvider = document.querySelector("#editing-provider");
const providerKey = document.querySelector("#provider-key");
const providerSave = document.querySelector("#provider-save");
const providerRemove = document.querySelector("#provider-remove");
const providerStatus = document.querySelector("#provider-status");
const providerNames = {openai:"OpenAI", anthropic:"Anthropic", qwen:"Qwen", ai_tunnel:"AI Tunnel"};
let selectedProvider;
let providerKeys = [];
let savingPreferences = false;
let changingKey = false;
let savedTheme = document.documentElement.dataset.theme;
let draftInterfaceLanguage;
let pendingPreferences = false;
let installedSkills;
const liveWorkspaceReady = new Promise((resolve) => {
  document.addEventListener("DOMContentLoaded", () => {
    const entry = document.querySelector("#demo-entry");
    if (entry.open) entry.addEventListener("close", resolve, {once:true});
    else resolve();
  }, {once:true});
});

settingsFooter.hidden = false;

for (const field of featureFields) {
  const saved = preference("localStorage", featurePreferenceKey(field.name));
  if (saved === "true" || saved === "false") serverFeaturePreferences.set(field.name, saved === "true");
}

document.querySelector("#live-model-settings").hidden = false;
document.querySelector("#primary-model-label").hidden = false;
document.querySelector("#live-language-note").hidden = false;
for (const button of settingsCategoryButtons) button.hidden = false;
for (const id of ["demo-profile","demo-language-note","demo-model-label","demo-model-settings","demo-settings-note","compare-models","comparison-source"])
  document.getElementById(id).hidden = true;

async function liveApi(path, method = "GET", body) {
  const url = new URL("/api/" + path, location.origin);
  url.searchParams.set("owner", liveOwner);
  const response = await fetch(url, {
    method, headers:body && {"Content-Type":"application/json"},
    body:body && JSON.stringify(body),
  });
  const data = await response.json();
  if (!response.ok) throw new Error(data.detail || data.error || "backend_unavailable");
  return data;
}

function renderLiveSettingsLabels() {
  const placeholder = modelPicker.querySelector('option[value=""]');
  if (placeholder) placeholder.textContent = t(liveBootstrap ? "None" : liveProblem || "Loading models…");
  const unavailable = modelPicker.querySelector("optgroup");
  if (unavailable) unavailable.label = t("Unavailable models");
  document.querySelector("#statistics-source").textContent = t("Real runs from this browser. Usage is reported by Souz.");
  for (const button of providerOptions.children) {
    const provider = button.dataset.provider;
    const configured = providerKeys.includes(provider);
    button.setAttribute("aria-pressed", String(provider === selectedProvider));
    button.querySelector("small").textContent = t(configured ? "Key configured" : "No key saved");
    button.classList.toggle("key-configured", configured);
  }
  editingProvider.textContent = selectedProvider ? " · " + (providerNames[selectedProvider] ?? selectedProvider) : "";
  for (const caption of mcpList.querySelectorAll("[data-mcp-caption]"))
    caption.textContent = t(caption.dataset.mcpCaption);
  if (typeof renderStandConnections === "function") renderStandConnections();
}

function refreshSettingsControls() {
  const settingsDisabled = !liveBootstrap || changingKey || savingPreferences;
  modelPicker.disabled = settingsDisabled;
  for (const button of interfaceLanguageButtons) button.disabled = settingsDisabled;
  for (const form of settingsForms) {
    form.querySelector("fieldset").disabled = settingsDisabled;
  }
  document.querySelector("#settings-general [data-theme-picker]").disabled = settingsDisabled;
  for (const button of providerOptions.children) button.disabled = changingKey || savingPreferences;
  providerKey.disabled = !selectedProvider || changingKey || savingPreferences;
  providerSave.disabled = providerKey.disabled;
  providerRemove.disabled = providerKey.disabled || !providerKeys.includes(selectedProvider);
  refreshSettingsFooter();
}

function selectedLiveModel() {
  const {models, settings} = liveBootstrap;
  return models.some(({model}) => model === settings.defaultModel) ? settings.defaultModel : models[0]?.model ?? "";
}

function canLaunchLive() {
  return !!liveBootstrap?.models.length && !changingKey && !savingPreferences;
}

function updateLiveBootstrap(bootstrap) {
  const prior = liveBootstrap?.settings;
  const draftModel = prior && modelPicker.value !== selectedLiveModel() ? modelPicker.value : null;
  const preserveLanguage = prior && draftInterfaceLanguage !== prior.interfaceLanguage;
  liveBootstrap = bootstrap;
  applySavedInterfaceLanguage(bootstrap.settings.interfaceLanguage, preserveLanguage);
  rememberFeaturePreferences(bootstrap.settings);
  liveProblem = bootstrap.models.length ? "" : "Unavailable";
  for (const {model, label} of bootstrap.models) {
    if (label) modelLabels.set(model, label);
  }
  const available = bootstrap.models.map(({model}) => new Option(modelLabel(model), model));
  if (!available.length) available.push(new Option("", ""));
  modelPicker.replaceChildren(...available);
  if (bootstrap.unavailableModels.length) {
    const group = document.createElement("optgroup");
    group.disabled = true;
    group.append(...bootstrap.unavailableModels.map((model) => new Option(model, model)));
    modelPicker.append(group);
  }
  modelPicker.value = bootstrap.models.some(({model}) => model === draftModel) ? draftModel : selectedLiveModel();
  renderLiveSettingsLabels();
  refreshSettingsControls();
  updateFeatureWarning();
  renderLaunch();
  if (!statisticsView.hidden) renderAnalysis();
}

function rememberFeaturePreferences(settings, changes = {}) {
  for (const field of featureFields) {
    const {name} = field;
    const value = liveBootstrap.features?.[name] === false ? changes[name] : settings[name];
    if (typeof value !== "boolean") continue;
    serverFeaturePreferences.set(name, value);
    remember("localStorage", featurePreferenceKey(name), String(value));
  }
}

function applySavedInterfaceLanguage(next, preserveDraft = false) {
  if (next !== "en" && next !== "ru") return;
  if (settings.language !== next) saveSetting("language", next);
  if (!preserveDraft) {
    draftInterfaceLanguage = next;
    if (language !== next) setReviewLanguage(next);
  }
}

function changeInterfaceLanguage(next) {
  if (!liveBootstrap || savingPreferences || changingKey || draftInterfaceLanguage === next) return;
  draftInterfaceLanguage = next;
  setReviewLanguage(next);
  refreshSettingsFooter(true);
}

function updateFeatureWarning() {
  for (const warning of featureNotice.querySelectorAll("[data-feature-warning]")) {
    const name = warning.dataset.featureWarning;
    const field = [...featureFields].find((item) => item.name === name);
    warning.hidden = liveBootstrap?.features?.[name] !== false || field.value !== "true";
  }
  featureNotice.hidden = !featureNotice.querySelector("p:not([hidden])");
}

function preferenceValue(field, settings) {
  if (field.hasAttribute("data-server-feature") && liveBootstrap.features?.[field.name] === false)
    return serverFeaturePreferences.get(field.name) ?? settings[field.name];
  return settings[field.name];
}

function populateTimeZones() {
  const localZone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  const shortcuts = new Set([...timeZonePicker.options].map(({value}) => value));
  if (localZone && !shortcuts.has(localZone)) {
    timeZonePicker.add(new Option(localZone, localZone));
    shortcuts.add(localZone);
  }
  const regions = new Map();
  for (const timeZone of Intl.supportedValuesOf?.("timeZone") ?? []) {
    if (shortcuts.has(timeZone)) continue;
    const region = timeZone.split("/")[0];
    if (!regions.has(region)) {
      const group = document.createElement("optgroup");
      group.label = region;
      regions.set(region, group);
    }
    regions.get(region).append(new Option(timeZone, timeZone));
  }
  timeZonePicker.append(...regions.values());
}

function showPreferences(form) {
  const {settings} = liveBootstrap;
  for (const field of form.querySelectorAll("[name]")) {
    const value = preferenceValue(field, settings);
    if (field.type === "checkbox") field.checked = value === true;
    else {
      const savedValue = value == null ? "" : String(value);
      if (field.hasAttribute("data-preserve-saved-option")) {
        field.querySelector("[data-saved-option]")?.remove();
        if (savedValue && ![...field.options].some((option) => option.value === savedValue)) {
          const option = new Option(savedValue, savedValue);
          option.dataset.savedOption = "";
          field.prepend(option);
        }
      }
      field.value = savedValue;
    }
  }
  if (form === toolForm) showTools();
  if (form === skillsForm) showSkills();
  if (form === mcpForm) {
    mcpList.replaceChildren();
    for (const [id, server] of Object.entries(settings.mcp ?? {})) addMcpServer(id, server);
    updateMcpEditor();
  }
  if (form === messagesForm) updateFeatureWarning();
}

function showTools() {
  const names = [...new Set([...(liveBootstrap.tools ?? []), ...(liveBootstrap.settings.enabledTools ?? [])])].sort();
  const enabled = new Set(liveBootstrap.settings.enabledTools);
  toolList.replaceChildren(...names.map((name) => {
    const label = document.createElement("label");
    const checkbox = document.createElement("input");
    label.className = "settings-check";
    checkbox.type = "checkbox";
    checkbox.value = name;
    checkbox.checked = enabled.has(name);
    label.append(checkbox, document.createTextNode(name));
    return label;
  }));
  document.querySelector("#tool-actions").hidden = !names.length;
  document.querySelector("#tools-empty").hidden = !!names.length;
}

function showSkills() {
  if (!installedSkills || !liveBootstrap) return;
  const disabled = new Set(liveBootstrap.settings.disabledSkills);
  if (!skillList.children.length) skillList.replaceChildren(...installedSkills.map(({id, description}) => {
    const row = document.createElement("li");
    const checkbox = document.createElement("input");
    const details = document.createElement("details");
    const name = document.createElement("summary");
    const text = document.createElement("p");
    checkbox.type = "checkbox";
    checkbox.value = id;
    checkbox.setAttribute("aria-label", id);
    name.textContent = id;
    text.textContent = description;
    details.append(name, text);
    row.append(checkbox, details);
    return row;
  }));
  for (const checkbox of skillList.querySelectorAll("input")) checkbox.checked = !disabled.has(checkbox.value);
}

function updateMcpEditor() {
  document.querySelector("#mcp-empty").hidden = !!mcpList.children.length;
  mcpAdd.disabled = mcpList.children.length >= 64;
}

function addMcpServer(id = "", server = {}) {
  const row = mcpTemplate.content.firstElementChild.cloneNode(true);
  row.querySelector("[data-mcp-id]").value = id;
  row.querySelector("[data-mcp-description]").value = server.description ?? "";
  row.querySelector("[data-mcp-url]").value = server.url ?? "";
  row.querySelector("[data-mcp-enabled]").checked = server.enabled ?? true;
  for (const caption of row.querySelectorAll("[data-mcp-caption]")) {
    caption.dataset.mcpCaption = caption.textContent;
    caption.textContent = t(caption.dataset.mcpCaption);
  }
  mcpList.append(row);
  return row;
}

function readMcpServers() {
  const entries = new Map();
  for (const row of mcpList.children) {
    const id = row.querySelector("[data-mcp-id]").value.trim();
    if (entries.has(id)) throw new Error("Server IDs must be unique.");
    entries.set(id, {
      enabled: row.querySelector("[data-mcp-enabled]").checked,
      description: row.querySelector("[data-mcp-description]").value.trim(),
      url: row.querySelector("[data-mcp-url]").value.trim(),
    });
  }
  return Object.fromEntries(entries);
}

function validateSettingsField(field) {
  if (field.validity.valid) return;
  const panel = field.closest("[data-settings-panel]");
  settingsCategoryButtons.find((button) => button.dataset.settingsSection === panel?.dataset.settingsPanel)?.click();
  field.reportValidity();
  throw new Error("Review the highlighted field.");
}

function collectPreferences(form, validate = false) {
  const {settings} = liveBootstrap;
  const changes = {};
  for (const field of form.querySelectorAll("[name]")) {
    let value = field.value.trim();
    if (field.type === "checkbox") value = field.checked;
    else if (field.type === "number") value = field.valueAsNumber;
    else if (field.hasAttribute("data-server-feature")) {
      if (!value) continue;
      value = value === "true";
    }
    if (value === (preferenceValue(field, settings) ?? "")) continue;
    if (validate) {
      validateSettingsField(field);
      if (field.name === "systemPrompt" && !value) {
        settingsCategoryButtons.find((button) => button.dataset.settingsSection === "agent")?.click();
        field.focus();
        throw new Error("This version of Souz needs a non-empty prompt to replace a saved one.");
      }
    }
    changes[field.name] = value;
  }
  if (form === toolForm) {
    const enabledTools = [...toolList.querySelectorAll("input:checked")].map((input) => input.value);
    if (JSON.stringify(enabledTools) !== JSON.stringify([...(settings.enabledTools ?? [])].sort()))
      changes.enabledTools = enabledTools;
  }
  if (form === skillsForm && installedSkills) {
    const previous = new Set(settings.disabledSkills);
    const disabled = new Set(previous);
    for (const checkbox of skillList.querySelectorAll("input")) {
      if (checkbox.checked) disabled.delete(checkbox.value);
      else disabled.add(checkbox.value);
    }
    if (disabled.size !== previous.size || [...disabled].some((id) => !previous.has(id)))
      changes.disabledSkills = [...disabled].sort();
  }
  if (form === mcpForm) {
    try {
      const mcp = readMcpServers();
      if (JSON.stringify(mcp) !== JSON.stringify(settings.mcp ?? {})) {
        if (validate) for (const field of mcpList.querySelectorAll("input")) validateSettingsField(field);
        changes.mcp = mcp;
      }
    } catch (error) {
      if (validate) settingsCategoryButtons.find((button) => button.dataset.settingsSection === "mcp")?.click();
      throw error;
    }
  }
  return changes;
}

function workspaceChanges(validate = false) {
  const changes = Object.assign({}, ...settingsForms.map((form) => collectPreferences(form, validate)));
  if (draftInterfaceLanguage !== liveBootstrap.settings.interfaceLanguage) changes.interfaceLanguage = draftInterfaceLanguage;
  if (modelPicker.value && modelPicker.value !== selectedLiveModel()) changes.defaultModel = modelPicker.value;
  return changes;
}

function preventUnsavedReload(event) {
  event.preventDefault();
  event.returnValue = "";
}

function refreshSettingsFooter(edited = false) {
  let dirty = savingPreferences && pendingPreferences;
  if (liveBootstrap && !savingPreferences) {
    try {
      dirty = savedTheme !== document.documentElement.dataset.theme || !!Object.keys(workspaceChanges()).length;
    } catch {
      dirty = true;
    }
  }
  settingsSave.disabled = !dirty || changingKey || savingPreferences;
  settingsReset.disabled = settingsSave.disabled;
  if (dirty !== pendingPreferences) {
    pendingPreferences = dirty;
    if (dirty) window.addEventListener("beforeunload", preventUnsavedReload);
    else window.removeEventListener("beforeunload", preventUnsavedReload);
  }
  if (edited === true) settingsStatus.textContent = dirty ? t("Unsaved changes") : "";
}

async function loadProviderKeys() {
  const {providers, configured} = await liveApi("provider-keys");
  providerKeys = configured;
  selectedProvider = providers[0];
  providerOptions.replaceChildren(...providers.map((provider) => {
    const button = document.createElement("button");
    const name = document.createElement("span");
    button.type = "button";
    button.dataset.provider = provider;
    name.textContent = providerNames[provider] ?? provider;
    button.append(name, document.createElement("small"));
    return button;
  }));
  renderLiveSettingsLabels();
  refreshSettingsControls();
}

async function loadLiveOwner() {
  document.querySelector("#tester-id").textContent = liveOwner;
  try {
    const [bootstrap] = await Promise.all([liveApi("bootstrap"), liveApi("testers").then(({items}) => {
      const testerName = document.querySelector("#tester-name");
      testerName.textContent = items.find(({id}) => id === liveOwner)?.label ?? liveOwner;
      testerName.hidden = items.length > 1;
      testerSelect.hidden = !testerName.hidden;
      if (!testerSelect.hidden) {
        testerSelect.replaceChildren(...items.map(({label, id}) => new Option(label, id)));
        testerSelect.value = liveOwner;
      }
    })]);
    updateLiveBootstrap(bootstrap);
    settingsForms.forEach(showPreferences);
    refreshSettingsFooter(true);
  } catch (error) {
    liveProblem = "Could not connect to Souz.";
    testerStatus.textContent = t(liveProblem) + " · " + error.message;
    settingsStatus.textContent = testerStatus.textContent;
    renderLiveSettingsLabels();
    refreshSettingsControls();
    renderLaunch();
  }
  try {
    await loadProviderKeys();
  } catch {
    providerStatus.textContent = t("Could not load provider keys.");
  }
}

function canSwitchTester() {
  if (pendingPreferences || savingPreferences || changingKey) {
    testerSelect.value = liveOwner;
    testerStatus.textContent = t("Save or discard settings before switching users.");
    return false;
  }
  if ([...reviewRuns.values()].some((run) => !isTerminal(run))) {
    testerSelect.value = liveOwner;
    testerStatus.textContent = t("Finish or stop active runs before switching testers.");
    return false;
  }
  return true;
}

function switchTester(owner) {
  if (!owner || owner === liveOwner || !canSwitchTester()) return;
  const url = new URL(location.href);
  url.searchParams.set("owner", owner);
  url.searchParams.set("settings", "user");
  url.hash = "settings";
  location.assign(url.href);
}

testerSelect.onchange = () => switchTester(testerSelect.value);
document.addEventListener("DOMContentLoaded", () => {
  const url = new URL(location.href);
  const section = url.searchParams.get("settings");
  const button = settingsCategoryButtons.find((item) => item.dataset.settingsSection === section);
  if (!button) return;
  button.click();
  url.searchParams.delete("settings");
  history.replaceState(null, "", url);
});
function savePanelTheme() {
  savedTheme = document.documentElement.dataset.theme;
  remember("localStorage", themeKey, savedTheme);
}

async function savePreferences() {
  if (settingsSave.disabled) return;
  let changes;
  try {
    changes = workspaceChanges(true);
  } catch (error) {
    settingsStatus.textContent = t(error.message);
    return;
  }
  savingPreferences = true;
  refreshSettingsControls();
  renderLaunch();
  settingsStatus.textContent = "";
  try {
    if (Object.keys(changes).length) {
      const {settings:saved} = await liveApi("settings", "PATCH", changes);
      liveBootstrap.settings = saved;
      applySavedInterfaceLanguage(saved.interfaceLanguage);
      rememberFeaturePreferences(saved, changes);
    }
    savePanelTheme();
    modelPicker.value = selectedLiveModel();
    settingsForms.forEach(showPreferences);
    renderLiveSettingsLabels();
    settingsStatus.textContent = t("Settings saved.");
  } catch (error) {
    settingsStatus.textContent = t("Could not save settings.") + " · " + error.message;
  } finally {
    savingPreferences = false;
    refreshSettingsControls();
    renderLaunch();
  }
}

settingsSave.onclick = savePreferences;
settingsReset.onclick = () => {
  modelPicker.value = selectedLiveModel();
  applySavedInterfaceLanguage(liveBootstrap.settings.interfaceLanguage);
  applyTheme(savedTheme);
  settingsForms.forEach(showPreferences);
  refreshSettingsFooter(true);
};
window.addEventListener("storage", (event) => {
  if (event.key !== themeKey) return;
  const keepPreview = document.documentElement.dataset.theme !== savedTheme;
  savedTheme = themes.includes(event.newValue) ? event.newValue : "light";
  if (!keepPreview) applyTheme(savedTheme);
  refreshSettingsFooter();
});
for (const event of ["input", "change"]) {
  settingsView.addEventListener(event, (e) => {
    if (!e.target.closest("[data-live-preferences], #workspace-model, [data-theme-picker]")) return;
    refreshSettingsFooter(true);
  });
}
for (const field of featureFields) field.addEventListener("change", updateFeatureWarning);

document.querySelector("#tool-all").onclick = () => {
  for (const tool of toolList.querySelectorAll("input")) tool.checked = true;
  refreshSettingsFooter(true);
};
document.querySelector("#tool-none").onclick = () => {
  for (const tool of toolList.querySelectorAll("input")) tool.checked = false;
  refreshSettingsFooter(true);
};
mcpAdd.onclick = () => {
  const row = addMcpServer();
  updateMcpEditor();
  refreshSettingsFooter(true);
  row.querySelector("[data-mcp-id]").focus();
};
mcpList.onclick = (event) => {
  const remove = event.target.closest("[data-mcp-remove]");
  if (!remove) return;
  const row = remove.closest(".mcp-server");
  const next = row.nextElementSibling ?? row.previousElementSibling;
  row.remove();
  updateMcpEditor();
  refreshSettingsFooter(true);
  (next?.querySelector("[data-mcp-remove]") ?? mcpAdd).focus();
};

providerOptions.onclick = (event) => {
  const button = event.target.closest("[data-provider]");
  if (!button || button.dataset.provider === selectedProvider) return;
  selectedProvider = button.dataset.provider;
  providerKey.value = "";
  providerStatus.textContent = "";
  renderLiveSettingsLabels();
  refreshSettingsControls();
};

async function changeProviderKey(method) {
  if (providerKey.disabled) return;
  const provider = selectedProvider;
  const body = method === "PUT" ? {apiKey:providerKey.value.trim()} : undefined;
  if (body && !body.apiKey) return;
  changingKey = true;
  providerKey.value = "";
  providerStatus.textContent = "";
  refreshSettingsControls();
  renderLaunch();
  try {
    const {configured} = await liveApi("provider-keys/" + provider, method, body);
    providerKeys = providerKeys.filter((key) => key !== provider);
    if (configured) providerKeys.push(provider);
    providerStatus.textContent = t(configured ? "Key saved." : "Key removed.");
    try {
      updateLiveBootstrap(await liveApi("bootstrap"));
    } catch {
      providerStatus.textContent += " " + t("Could not connect to Souz.");
    }
  } catch (error) {
    providerStatus.textContent = t("Could not change the key.") + " · " + error.message;
  } finally {
    changingKey = false;
    renderLiveSettingsLabels();
    refreshSettingsControls();
    renderLaunch();
  }
}

providerForm.onsubmit = (event) => {
  event.preventDefault();
  void changeProviderKey("PUT");
};
providerRemove.onclick = () => {
  if (confirm(t("Remove this user's key for the selected provider?"))) void changeProviderKey("DELETE");
};
modelPicker.replaceChildren(new Option("", ""));
populateTimeZones();
renderLiveSettingsLabels();
refreshSettingsControls();
void liveWorkspaceReady.then(loadLiveOwner);
void liveWorkspaceReady.then(async () => {
  try {
    ({items:installedSkills} = await liveApi("skills"));
    document.querySelector("#skills-empty").hidden = installedSkills.length > 0;
    showSkills();
  } catch {
    document.querySelector("#skills-error").hidden = false;
  } finally {
    document.querySelector("#skills-loading").hidden = true;
  }
});

function prepareLiveRun(run, source, preview) {
  run.live = true;
  run.transport = "websocket";
  run.parts = source?.parts ? structuredClone(source.parts) : preview ?? buildParts(run.key, run.started);
  run.model = source?.model ?? selectedLiveModel();
  const original = source?.liveOptions ?? liveBootstrap.settings;
  run.liveOptions = {locale:original.locale, timeZone:original.timeZone};
  run.owner = liveOwner;
  run.ownerLabel = liveBootstrap.user.label;
  run.partIndex = 0;
  run.turnIndex = 0;
  run.results = [];
  run.calls = [];
  run.liveTurns = [];
  run.inputs = run.parts.map(() => []);
  run.playback = source?.inputs ? structuredClone(source.inputs) : [];
  prepareLivePart(run);
}

function prepareLivePart(run) {
  const opening = partOpening(currentPart(run), run.partIndex + 1, run.elapsed);
  const first = opening.at(-1);
  run.messages.push(...opening);
  const history = opening.slice(0, -1).map((m) => ({
    role:m.who === "You" ? "user" : "assistant", text:m.text, requestId:crypto.randomUUID(),
  }));
  run.pendingTurn = {content:first.text, history, clientMessageId:crypto.randomUUID()};
  run.state = "running";
}

function replyLive(run, content) {
  run.inputs[run.partIndex].push({text:content});
  run.turnIndex += 1;
  queueLiveMessage(run, content);
  delete run.draft;
}

function queueLiveMessage(run, content) {
  message(run, "You", content);
  run.pendingTurn = {content, history:[], clientMessageId:crypto.randomUUID()};
  run.state = "running";
}

const backendEventNames = {
  "message.created":"Message saved",
  "execution.started":"Execution started",
  "execution.finished":"Execution completed",
  "execution.failed":"Execution failed",
  "execution.cancelled":"Run stopped",
  "thread.completed":"Execution completed",
  "thread.failed":"Execution failed",
  "thread.cancelled":"Run stopped",
  "tool.call.started":"Tool call started",
  "tool.call.finished":"Tool call finished",
  "tool.call.failed":"Tool call failed",
};
async function readLiveEvents(run) {
  const {items, clientEvents = []} = await liveApi("chats/" + run.chatId + "/events?afterSeq=" + (run.cursor ?? 0));
  const newClientEvents = clientEvents.filter((entry) => !run.events.some((seen) =>
    seen.executionId === entry.executionId && seen.data.toolCallId === entry.payload.toolCallId));
  const newEvents = [...items, ...newClientEvents].sort((a, b) => Date.parse(a.createdAt) - Date.parse(b.createdAt));
  for (const entry of newEvents) {
    if (entry.seq != null) run.cursor = Math.max(run.cursor ?? 0, entry.seq);
    const elapsed = Date.parse(entry.createdAt) - run.started;
    run.events.push({at:Math.max(0, elapsed), title:backendEventNames[entry.type] || entry.type,
      data:entry.payload || {}, backendType:entry.type, executionId:entry.executionId});
  }
}

async function advanceLive(run) {
  if (advancingRuns.has(run.id) || isTerminal(run)) return;
  advancingRuns.add(run.id);
  try {
    if (run.state === "waiting") {
      const input = nextRecordedInput(run)?.text ?? proposedTurn(run);
      if (!input || run.stopRequested) return;
      replyLive(run, input);
      recordStep(run);
    }
    const turn = run.pendingTurn;
    if (!turn) return;
    const transport = run.transport ?? "http";
    if (!run.chatId) {
      const chat = await liveApi("chats", "POST", {requestId:run.id, title:runName(run).slice(0,160)});
      run.chatId = chat.id;
      recordStep(run);
    }
    const path = "chats/" + run.chatId + "/";
    if (!run.stopRequested && !turn.executionId) {
      if (turn.history.length) await liveApi(path + "history", "POST", {history:turn.history});
      if (!run.stopRequested) {
        const result = await liveApi(path + "messages", "POST", {
          content:turn.content, clientMessageId:turn.clientMessageId, model:run.model,
          options:run.liveOptions, transport,
        });
        turn.executionId = result.execution.id;
        recordStep(run);
      }
    }
    if (run.stopRequested && turn.executionId && !turn.cancelSent) {
      const cancellation = transport === "websocket"
        ? {threadId:turn.executionId, requestId:turn.cancelRequestId ??= crypto.randomUUID()} : undefined;
      try {
        await liveApi(path + "cancel-active", "POST", cancellation);
        turn.cancelSent = true;
      }
      catch (error) {
        if (error.message === "backend_unavailable" || error.message.startsWith("chat_socket_") ||
            error.message === "chat_command_timeout") throw error;
        turn.cancelSent = true;
      }
    }
    await readLiveEvents(run);
    delete turn.connectionRetries;
    if (run.stopRequested && !turn.executionId) {
      run.state = "cancelled";
      return;
    }
    const terminal = run.events.find((entry) => entry.executionId === turn.executionId &&
      ["execution.finished", "execution.failed", "execution.cancelled",
        "thread.completed", "thread.failed", "thread.cancelled"].includes(entry.backendType));
    if (!terminal) {
      if (Date.now() - (turn.pollStarted ??= Date.now()) > 180000) throw new Error("execution_timeout");
      return;
    }
    const payload = terminal.data;
    if (terminal.backendType === "execution.failed" || terminal.backendType === "thread.failed")
      throw new Error(payload.errorCode || payload.error?.code || "execution_failed");
    if (terminal.backendType.endsWith(".cancelled")) {
      run.state = "cancelled";
      return;
    }
    const lastModel = run.events.findLast((entry) => entry.executionId === turn.executionId && entry.backendType === "execution.started");
    const execution = transport === "websocket"
      ? await liveApi(path + "executions/" + turn.executionId).catch(() => null) : null;
    run.effectiveModel = execution?.model ?? lastModel?.data.model ?? run.model;
    let response = payload.response;
    if (transport === "http") {
      const {items} = await liveApi(path + "messages");
      response = items.find((item) => item.id === payload.assistantMessageId)?.content;
    }
    const usage = execution?.usage ?? payload;
    if (Number.isFinite(usage.totalTokens)) {
      run.liveTurns.push({turn:run.liveTurns.length + 1, input:usage.promptTokens,
        output:usage.completionTokens, cached:usage.precachedTokens, total:usage.totalTokens});
      run.liveTokenTotal = run.liveTurns.reduce((sum, entry) => sum + entry.total, 0);
    }
    if (response) message(run, "Souz", response);
    delete run.pendingTurn;
    if (run.stopRequested) {
      run.state = "cancelled";
    } else if (run.manual) {
      run.results = [{observed:response ?? ""}];
      run.state = "completed";
    } else if (run.turnIndex + 1 < currentPart(run).turns.length) {
      run.state = "waiting";
    } else {
      run.results.push({step:run.partIndex + 1, scenario:currentPart(run).key, observed:response ?? ""});
      if (run.partIndex + 1 < run.parts.length) {
        run.partIndex += 1;
        run.turnIndex = 0;
        prepareLivePart(run);
      } else run.state = "completed";
    }
  } catch (error) {
    const turn = run.pendingTurn;
    if (turn && ["chat_socket_unavailable", "chat_socket_timeout", "chat_command_timeout", "backend_unavailable", "Failed to fetch"]
      .includes(error.message) && (turn.connectionRetries ?? 0) < 3) {
      turn.connectionRetries = (turn.connectionRetries ?? 0) + 1;
      return;
    }
    run.state = "failed";
    run.liveError = error.message;
  } finally {
    advancingRuns.delete(run.id);
    run.elapsed = Date.now() - run.started;
    recordStep(run);
  }
}

function renderLiveUsage(run) {
  document.querySelector("#review-tokens").textContent = numberText(run.liveTokenTotal);
  document.querySelector("#review-cost").textContent = "—";
  document.querySelector("#review-call-label").textContent = t("Usage by turn");
  document.querySelector("#review-call-count").textContent = "";
  document.querySelector("#review-call-list").innerHTML = run.liveTurns.length
    ? miniTable(["Turn","Input","Output","Cached input","Total tokens"],
      run.liveTurns.map(({turn,input,output,cached,total}) => [turn,input,output,cached,total].map(numberText)))
    : t("Usage has not been reported yet.");
}
