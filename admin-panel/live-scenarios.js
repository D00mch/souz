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
const languageThemeNote = document.querySelector("#language-theme-note");
const polzaSearchToggle = document.querySelector("#polza-search-enabled");
const polzaSearchState = document.querySelector("#polza-search-state");
const polzaSearchWarning = document.querySelector("#polza-search-warning");
const polzaSearchKey = settingsPrefix + "polzaWebSearch";
const settingsForms = [...document.querySelectorAll("[data-live-preferences]")];
const toolForm = document.querySelector("#settings-tools");
const toolList = document.querySelector("#tool-list");
const mcpForm = document.querySelector("#settings-mcp");
const mcpList = document.querySelector("#mcp-list");
const mcpTemplate = document.querySelector("#mcp-server-template");
const mcpAdd = document.querySelector("#mcp-add");
const mcpIssues = {
  AUTHORIZATION_REQUIRED:["Authorization required", "This MCP server requires a token and a matching authorization profile. Ask the stand administrator for the profile name."],
  ACCESS_DENIED:["Access denied", "The MCP server denied access. Ask the stand administrator to check the token permissions."],
  UNAVAILABLE:["Could not connect", "Could not establish an MCP session. Check the URL and confirm that the server is reachable from Souz."],
};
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
let changingMcp = false;
let savedTheme = document.documentElement.dataset.theme;
let draftInterfaceLanguage;
let savedPolzaSearch = preference("localStorage", polzaSearchKey) === "true";
let draftPolzaSearch = savedPolzaSearch;
let pendingPreferences = false;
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
for (const id of ["demo-profile","demo-language-note","demo-model-label","demo-model-settings","demo-settings-note","compare-models","statistics-source","comparison-source"])
  document.getElementById(id).hidden = true;

async function liveApi(path, method = "GET", body, signal) {
  const url = new URL("/api/" + path, location.origin);
  url.searchParams.set("owner", liveOwner);
  const response = await fetch(url, {
    method, headers:body && {"Content-Type":"application/json"},
    body:body && JSON.stringify(body), signal,
  });
  const data = await response.json();
  if (!response.ok) throw Object.assign(new Error(data.detail || data.error || "backend_unavailable"), {code:data.error});
  return data;
}

function renderLiveSettingsLabels() {
  const placeholder = modelPicker.querySelector('option[value=""]');
  if (placeholder) placeholder.textContent = t(liveBootstrap ? "None" : liveProblem || "Loading models…");
  const unavailable = modelPicker.querySelector("optgroup");
  if (unavailable) unavailable.label = t("Unavailable models");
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
  for (const row of mcpList.children) renderMcpConnection(row);
  if (typeof renderStandConnections === "function") renderStandConnections();
  renderPolzaSearchSetting();
}

function renderPolzaSearchSetting() {
  const available = liveBootstrap?.features?.polzaWebSearch === true;
  polzaSearchToggle.disabled = !available || changingKey || savingPreferences;
  polzaSearchToggle.checked = available && draftPolzaSearch;
  polzaSearchState.textContent = t(available ? (polzaSearchToggle.checked ? "On" : "Off") : "Inactive");
  polzaSearchWarning.hidden = liveBootstrap?.features?.polzaWebSearch !== false;
  if (!polzaSearchWarning.hidden) {
    polzaSearchWarning.textContent = t(standState?.enabled === false
      ? "Ask the stand administrator to configure a Polza connection to activate web search."
      : "Add a Polza API key under Model → External models and apply the connection to activate web search.");
  }
}

function panelWebSearchEnabled() {
  return savedPolzaSearch && liveBootstrap?.features?.polzaWebSearch === true;
}

function refreshSettingsControls() {
  const settingsDisabled = !liveBootstrap || changingKey || savingPreferences || changingMcp;
  modelPicker.disabled = settingsDisabled;
  for (const button of interfaceLanguageButtons) button.disabled = settingsDisabled;
  for (const form of settingsForms) {
    form.querySelector("fieldset").disabled = settingsDisabled;
  }
  document.querySelector("#settings-general [data-theme-picker]").disabled = settingsDisabled;
  for (const button of providerOptions.children) button.disabled = changingKey || savingPreferences;
  providerKey.disabled = !selectedProvider || settingsDisabled;
  providerSave.disabled = providerKey.disabled;
  providerRemove.disabled = providerKey.disabled || !providerKeys.includes(selectedProvider);
  renderPolzaSearchSetting();
  updateMcpEditor();
  syncWorkspaceSelects(settingsView);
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
  if (form === messagesForm) updateFeatureWarning();
  syncWorkspaceSelects(form);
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

function updateMcpEditor() {
  document.querySelector("#mcp-empty").hidden = !!mcpList.children.length;
  mcpForm.querySelector("fieldset").disabled = !liveBootstrap || changingMcp || changingKey || savingPreferences;
  mcpAdd.disabled = mcpList.children.length >= 64;
}

function renderMcpConnection(row) {
  const state = row.dataset.state;
  const active = state === "active";
  const pending = state === "checking";
  const issue = mcpIssues[state];
  row.querySelector("[data-mcp-status]").textContent = t(issue?.[0] ??
    (active ? "Active" : pending ? "Checking MCP connection…" : "Inactive"));
  const action = row.querySelector("[data-mcp-connect]");
  action.textContent = t(active ? "Disconnect" : "Connect");
  action.classList.toggle("primary", !active);
  for (const field of row.querySelectorAll("input")) field.readOnly = active;
  const warning = row.querySelector("[data-mcp-warning]");
  const detail = row.dataset.warning || issue?.[1];
  warning.hidden = !detail;
  warning.textContent = detail ? t(detail) : "";
}

function addMcpServer(id = "", server = {}) {
  const row = mcpTemplate.content.firstElementChild.cloneNode(true);
  row.querySelector("[data-mcp-id]").value = id;
  row.querySelector("[data-mcp-description]").value = server.description ?? "";
  row.querySelector("[data-mcp-url]").value = server.url ?? "";
  row.querySelector("[data-mcp-auth-profile]").value = server.authProfile ?? "";
  row.dataset.savedId = id;
  row.dataset.state = server.enabled && server.url ? "active" : "inactive";
  for (const caption of row.querySelectorAll("[data-mcp-caption]")) {
    caption.dataset.mcpCaption = caption.textContent;
    caption.textContent = t(caption.dataset.mcpCaption);
  }
  renderMcpConnection(row);
  mcpList.append(row);
  return row;
}

function mcpServerDraft(row) {
  for (const field of row.querySelectorAll("input")) validateSettingsField(field);
  const serverId = row.querySelector("[data-mcp-id]").value.trim();
  if ([...mcpList.children].some((other) => other !== row && other.querySelector("[data-mcp-id]").value.trim() === serverId))
    throw new Error("Server IDs must be unique.");
  const authProfile = row.querySelector("[data-mcp-auth-profile]").value.trim();
  return {serverId, server:{
    enabled:true,
    description:row.querySelector("[data-mcp-description]").value.trim(),
    url:row.querySelector("[data-mcp-url]").value.trim(),
    ...(authProfile && {authProfile}),
  }};
}

async function saveMcpServer(originalId, serverId, server) {
  const {settings} = await liveApi("bootstrap");
  const current = new Map(Object.entries(settings.mcp ?? {}));
  if (originalId && JSON.stringify(current.get(originalId)) !== JSON.stringify(liveBootstrap.settings.mcp?.[originalId]))
    throw new Error("MCP settings changed. Refresh the page and try again.");
  if (server && serverId !== originalId && current.has(serverId))
    throw new Error("Server IDs must be unique.");
  if (originalId) current.delete(originalId);
  if (server) current.set(serverId, server);
  const {settings:saved} = await liveApi("settings", "PATCH", {mcp:Object.fromEntries(current)});
  liveBootstrap.settings.mcp = saved.mcp;
}

async function changeMcpConnection(row, remove) {
  const originalId = row.dataset.savedId;
  const previous = row.dataset.state;
  const disconnect = previous === "active" && !remove;
  let draft;
  if (!remove && !disconnect) {
    try { draft = mcpServerDraft(row); }
    catch (error) {
      row.dataset.warning = error.message;
      renderMcpConnection(row);
      return;
    }
  }
  changingMcp = true;
  delete row.dataset.warning;
  if (draft) row.dataset.state = "checking";
  renderMcpConnection(row);
  refreshSettingsControls();
  try {
    if (draft) {
      const {status} = await liveApi("mcp/check", "POST", draft);
      if (status !== "AVAILABLE") {
        row.dataset.state = Object.hasOwn(mcpIssues, status) ? status : "UNAVAILABLE";
        return;
      }
      await saveMcpServer(originalId, draft.serverId, draft.server);
      row.dataset.savedId = draft.serverId;
      row.dataset.state = "active";
    } else if (disconnect) {
      await saveMcpServer(originalId, originalId, {...liveBootstrap.settings.mcp[originalId], enabled:false});
      row.dataset.state = "inactive";
    } else {
      if (originalId) await saveMcpServer(originalId);
      row.remove();
    }
  } catch (error) {
    row.dataset.state = draft ? "UNAVAILABLE" : previous;
    row.dataset.warning = error.code === "not_found" && draft
      ? "This version of Souz cannot check MCP connections." : error.message;
  } finally {
    changingMcp = false;
    renderMcpConnection(row);
    refreshSettingsControls();
    (row.isConnected ? row.querySelector("[data-mcp-connect]") : mcpAdd).focus({preventScroll:true});
  }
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
  const generalChanged = !!liveBootstrap && (savedTheme !== document.documentElement.dataset.theme ||
    draftInterfaceLanguage !== liveBootstrap.settings.interfaceLanguage);
  languageThemeNote.hidden = !generalChanged;
  let dirty = savingPreferences && pendingPreferences;
  if (liveBootstrap && !savingPreferences) {
    try {
      dirty = generalChanged || draftPolzaSearch !== savedPolzaSearch || !!Object.keys(workspaceChanges()).length;
    } catch {
      dirty = true;
    }
  }
  settingsSave.disabled = !dirty || changingKey || savingPreferences || changingMcp;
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
      syncWorkspaceSelect(testerSelect);
    })]);
    updateLiveBootstrap(bootstrap);
    settingsForms.forEach(showPreferences);
    mcpList.replaceChildren();
    for (const [id, server] of Object.entries(bootstrap.settings.mcp ?? {})) addMcpServer(id, server);
    updateMcpEditor();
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
  if (pendingPreferences || savingPreferences || changingKey || changingMcp) {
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
    if (draftPolzaSearch !== savedPolzaSearch) {
      savedPolzaSearch = draftPolzaSearch;
      remember("localStorage", polzaSearchKey, String(savedPolzaSearch));
    }
    modelPicker.value = selectedLiveModel();
    settingsForms.forEach(showPreferences);
    renderLiveSettingsLabels();
    settingsStatus.textContent = t("Settings saved.");
  } catch (error) {
    settingsStatus.textContent = t("Could not save settings.") + " · " + t(error.message);
  } finally {
    savingPreferences = false;
    refreshSettingsControls();
    renderLaunch();
  }
}

settingsSave.onclick = savePreferences;
settingsReset.onclick = () => {
  modelPicker.value = selectedLiveModel();
  syncWorkspaceSelect(modelPicker);
  applySavedInterfaceLanguage(liveBootstrap.settings.interfaceLanguage);
  applyTheme(savedTheme);
  draftPolzaSearch = savedPolzaSearch;
  renderPolzaSearchSetting();
  settingsForms.forEach(showPreferences);
  refreshSettingsFooter(true);
};
window.addEventListener("storage", (event) => {
  if (event.key === polzaSearchKey) {
    const edited = draftPolzaSearch !== savedPolzaSearch;
    savedPolzaSearch = event.newValue === "true";
    if (!edited) draftPolzaSearch = savedPolzaSearch;
    renderPolzaSearchSetting();
    refreshSettingsFooter();
  }
  if (event.key !== themeKey) return;
  const keepPreview = document.documentElement.dataset.theme !== savedTheme;
  savedTheme = themes.includes(event.newValue) ? event.newValue : "light";
  if (!keepPreview) applyTheme(savedTheme);
  refreshSettingsFooter();
});
polzaSearchToggle.onchange = () => {
  draftPolzaSearch = polzaSearchToggle.checked;
  renderPolzaSearchSetting();
  refreshSettingsFooter(true);
};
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
  row.querySelector("[data-mcp-id]").focus();
};
mcpList.onclick = (event) => {
  const action = event.target.closest("[data-mcp-connect], [data-mcp-remove]");
  if (action && !action.matches(":disabled"))
    void changeMcpConnection(action.closest(".mcp-server"), action.hasAttribute("data-mcp-remove"));
};
mcpList.oninput = (event) => {
  const row = event.target.closest(".mcp-server");
  if (!row || row.dataset.state === "active") return;
  row.dataset.state = "inactive";
  delete row.dataset.warning;
  renderMcpConnection(row);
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
  "assistant.message":"Intermediate message",
  "message.created":"Message saved",
  "execution.started":"Execution started",
  "execution.finished":"Execution completed",
  "execution.failed":"Execution failed",
  "execution.cancelled":"Run stopped",
  "thread.completed":"Execution completed",
  "thread.failed":"Execution failed",
  "thread.cancelled":"Run stopped",
  "thread.status":"Thread status",
  "tool.call.started":"Tool call started",
  "tool.call.finished":"Tool call finished",
  "tool.call.failed":"Tool call failed",
  "tool.call.timed_out":"Tool call timed out",
};

const threadStatusLabels = {
  queued:"Queued", running:"Running", waiting_option:"Waiting for a reply", cancelling:"Stopping…",
  completed:"Completed", cancelled:"Run stopped", failed:"Execution failed", disconnected:"Runtime unavailable",
};

function isLiveConnectionError(error) {
  return ["chat_socket_unavailable", "chat_socket_timeout", "chat_command_timeout", "backend_unavailable", "Failed to fetch"]
    .includes(error.code ?? error.message);
}

async function readLiveEvents(run) {
  const turn = run.pendingTurn;
  const checkStatus = run.transport === "websocket" && turn?.executionId && Date.now() >= (turn.nextStatusCheck ?? 0);
  const query = new URLSearchParams({afterSeq:run.cursor ?? 0});
  if (checkStatus) {
    query.set("threadId", turn.executionId);
    if (turn.webSearch) query.set("webSearch", "true");
  }
  const {items, clientEvents = [], threadStatus} = await liveApi("chats/" + run.chatId + "/events?" + query);
  if (checkStatus) {
    turn.nextStatusCheck = Date.now() + 2000;
    turn.threadStatus = threadStatus?.threadId === turn.executionId ? threadStatus : null;
  }
  const newClientEvents = clientEvents.filter((entry) => !run.events.some((seen) =>
    entry.clientEventId ? seen.clientEventId === entry.clientEventId :
      seen.executionId === entry.executionId && seen.data.toolCallId === entry.payload.toolCallId));
  const newEvents = [...items, ...newClientEvents].sort((a, b) => Date.parse(a.createdAt) - Date.parse(b.createdAt));
  appendLiveEvents(run, newEvents);
}

function appendLiveEvents(run, events) {
  for (const entry of events) {
    if (entry.seq != null) run.cursor = Math.max(run.cursor ?? 0, entry.seq);
    const at = Math.max(0, Date.parse(entry.createdAt) - run.started);
    run.events.push({at, title:backendEventNames[entry.type] || entry.type,
      data:entry.payload || {}, backendType:entry.type, executionId:entry.executionId, clientEventId:entry.clientEventId});
    if (entry.type === "assistant.message" && entry.clientEventId && run.pendingTurn?.executionId === entry.executionId &&
        entry.executionId != null)
      run.messages.push({who:"Souz", text:entry.payload.content, at, intermediate:true});
  }
}

function terminalExecutionStatus(type) {
  const status = type?.split(".").at(-1);
  return status === "finished" ? "completed" : status;
}

function saveExecutionDetails(run, turn, execution, terminal, status) {
  const snapshot = turn.threadStatus;
  const detail = {
    id:turn.executionId, status, model:execution?.model, provider:execution?.provider,
    startedAt:execution?.startedAt ?? snapshot?.startedAt,
    finishedAt:execution?.finishedAt ?? snapshot?.finishedAt ?? terminal?.createdAt,
  };
  (run.executions ??= []).push(detail);
  if (detail.model) run.effectiveModel = detail.model;
  const usage = execution?.usage ?? terminal?.data;
  if (Number.isFinite(usage?.totalTokens)) {
    run.liveTurns.push({turn:run.executions.length, input:usage.promptTokens,
      output:usage.completionTokens, cached:usage.precachedTokens, total:usage.totalTokens});
    run.liveTokenTotal = run.liveTurns.reduce((sum, entry) => sum + entry.total, 0);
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
    const demoTrains = Object.hasOwn(liveDemoScenarios, run.key);
    run.webSearch ??= !demoTrains && (!!run.chatId || panelWebSearchEnabled());
    turn.webSearch ??= run.webSearch && panelWebSearchEnabled();
    if (!run.chatId) {
      const chat = await liveApi("chats", "POST", {requestId:run.id, title:runName(run).slice(0,160), demoTrains,
        webSearch:run.webSearch});
      run.chatId = chat.id;
      if (run.manual && saveChatReference(run) && !historyView.hidden) renderHistory();
      recordStep(run);
    }
    const path = "chats/" + run.chatId + "/";
    if (!run.stopRequested && !turn.executionId) {
      if (turn.history.length) await liveApi(path + "history", "POST", {history:turn.history});
      if (run.manual && turn.userSettings === undefined) {
        turn.userSettings = await liveApi("settings").catch(() => null);
        saveManualChat();
      }
      if (!run.stopRequested) {
        const result = await liveApi(path + "messages", "POST", {
          content:turn.content, clientMessageId:turn.clientMessageId, model:run.model,
          options:run.liveOptions, transport, webSearch:turn.webSearch,
        });
        turn.executionId = result.execution.id;
        if (run.manual) {
          run.latestUserSettings = turn.userSettings;
          delete turn.userSettings;
        }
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
        if (isLiveConnectionError(error)) throw error;
        if (error.code !== "thread_already_terminal") throw error;
        turn.cancelSent = true;
      }
    }
    await readLiveEvents(run);
    delete turn.connectionRetries;
    if (run.stopRequested && !turn.executionId) {
      run.state = "cancelled";
      return;
    }
    const terminal = run.events.find((entry) => entry.executionId === turn.executionId && executionEndEvents.has(entry.backendType));
    const status = terminalExecutionStatus(terminal?.backendType) ?? turn.threadStatus?.status;
    if (!["completed", "failed", "cancelled"].includes(status)) {
      if (turn.threadStatus?.alive === false) {
        saveExecutionDetails(run, turn, null, null, "disconnected");
        throw new Error("The agent runtime stopped responding.");
      }
      if (turn.threadStatus?.alive) delete turn.pollStarted;
      else if (Date.now() - (turn.pollStarted ??= Date.now()) > 180000)
        throw new Error("execution_timeout");
      return;
    }
    const payload = terminal?.data ?? {};
    const execution = await liveApi(path + "executions/" + turn.executionId).catch(() => null);
    if (status === "failed") {
      saveExecutionDetails(run, turn, execution, terminal, status);
      const code = execution?.errorCode ?? payload.errorCode ?? payload.error?.code ?? turn.threadStatus?.error?.code;
      const detail = execution?.errorMessage ?? payload.error?.message ?? payload.message ?? turn.threadStatus?.error?.message;
      throw new Error([detail, code].filter(Boolean).join(" · ") || "execution_failed");
    }
    if (status === "cancelled") {
      saveExecutionDetails(run, turn, execution, terminal, status);
      delete run.pendingTurn;
      run.state = "cancelled";
      return;
    }
    let response = payload.response;
    if (typeof response !== "string") {
      const assistantId = execution?.assistantMessageId ?? payload.assistantMessageId;
      if (!assistantId && !terminal) return;
      const {items} = await liveApi(path + "messages");
      response = items.find((item) => item.id === assistantId)?.content;
      if (typeof response !== "string" && !terminal) return;
    }
    saveExecutionDetails(run, turn, execution, terminal, status);
    if (response) message(run, "Souz", response);
    delete run.pendingTurn;
    if (run.stopRequested && !run.manual) {
      run.state = "cancelled";
    } else if (run.manual) {
      run.results = [{observed:response ?? ""}];
      run.state = "completed";
    } else if (run.turnIndex + 1 < currentPart(run).turns.length) {
      run.state = "waiting";
    } else {
      run.results.push({step:run.partIndex + 1, scenario:currentPart(run).key, observed:response ?? ""});
      if (demoTrains) finishDemoTrainRun(run, response);
      else if (run.partIndex + 1 < run.parts.length) {
        run.partIndex += 1;
        run.turnIndex = 0;
        prepareLivePart(run);
      } else run.state = "completed";
    }
  } catch (error) {
    const turn = run.pendingTurn;
    if (turn && isLiveConnectionError(error) && (turn.connectionRetries ?? 0) < 3) {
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

function finishDemoTrainRun(run, response) {
  const calls = run.events.filter((entry) => entry.data.simulated === true && entry.data.name === "demo.trains");
  const schedule = calls.some((entry) => entry.backendType === "tool.call.finished" &&
    entry.data.arguments?.operation === "schedule" && entry.data.resultPreview?.simulated);
  if (run.key === "demo-trains-error") {
    const ticketError = calls.some((entry) => entry.backendType === "tool.call.failed" &&
      entry.data.resultPreview?.error?.code === "demo_ticket_service_unavailable");
    const message = ticketError ? "The test ticket service is unavailable." : "The agent did not trigger the test ticket error.";
    throw new Error(message);
  }
  run.graded = true;
  run.verdict = schedule && /\bDEMO-202\b/i.test(response ?? "") && /\b14:20\b/.test(response ?? "") ? "pass" : "fail";
  run.state = "completed";
}

function renderLiveUsage(run) {
  document.querySelector("#review-tokens").textContent = numberText(run.liveTokenTotal);
  document.querySelector("#review-cost").textContent = "—";
  document.querySelector("#review-call-label").textContent = t("Usage by turn");
  document.querySelector("#review-call-count").textContent = "";
  const rows = new Map((run.executions ?? []).map((execution, index) => [index + 1, {
    time:executionDuration(execution),
  }]));
  for (const {turn, input, output, cached, total} of run.liveTurns)
    rows.set(turn, {...rows.get(turn), input, output, cached, total});
  document.querySelector("#review-call-list").innerHTML = rows.size
    ? miniTable(["Turn","Execution time","Input","Output","Cached input","Total tokens"],
      [...rows].map(([turn, {time,input,output,cached,total}]) =>
        [numberText(turn), duration(time), ...[input,output,cached,total].map(numberText)]))
    : t("Usage has not been reported yet.");
}
