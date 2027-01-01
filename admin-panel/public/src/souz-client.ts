import { api, liveOwner, preference, remember } from "./context.ts";
import { element, cloneRow } from "./dom.ts";
import { settingsPatch, errorCode, errorMessage, type Bootstrap, type Settings } from "../../shared/panel.ts";
import { syncWorkspaceSelect, syncWorkspaceSelects } from "./workspace-picker.ts";
import { settingsView, providerNames, modelPicker, settingsCategoryButtons, interfaceLanguageButtons, settingsPrefix, savedInterfaceLanguage, saveInterfaceLanguage, restoreSettingsCategory } from "./workspace.ts";
import { t, modelLabels, language, modelLabel } from "./locale.ts";
import { themes, themeKey, applyTheme } from "./theme.ts";
import { setupConnections } from "./stand-connections.ts";
import { renderAnalysis, statisticsView } from "./analysis.ts";

export let liveBootstrap:Bootstrap|undefined;
let liveProblem = "";
let unavailableSavedModel:string|undefined;
let renderLaunch:()=>void;
let setReviewLanguage:(language:string)=>void;
let hasActiveRuns:()=>boolean;
const connections = setupConnections(updateLiveBootstrap, showUnavailableSavedModel, () => {
  if (unavailableSavedModel) {
    showReplacementModels(unavailableSavedModel);
    refreshSettingsControls();
  }
});

const savedModelNotice = element("#saved-model-notice");
const lastModelsKey = settingsPrefix + "modelAliases";
const manualModel = new Option("", "");
const modelAliasRow = element("#model-alias-row");
const modelAlias = element<HTMLInputElement>("#model-alias");
const testerSelect = element<HTMLSelectElement>("#tester-select");
const testerStatus = element("#tester-status");
const settingsFooter = element("#settings-footer");
const settingsSave = element<HTMLButtonElement>("#settings-save");
const settingsReset = element<HTMLButtonElement>("#settings-reset");
const settingsStatus = element("#settings-status");
const languageThemeNote = element("#language-theme-note");
const polzaSearchCard = element("#polza-search-card");
const polzaSearchAction = element<HTMLButtonElement>("#polza-search-action");
const polzaSearchState = element("#polza-search-state");
const searchConfigure = element<HTMLButtonElement>("#polza-configure");
const searchForm = element<HTMLFormElement>("#polza-settings");
const searchModel = element<HTMLInputElement>('[name="modelId"]', searchForm);
const searchKey = element<HTMLInputElement>('[name="apiKey"]', searchForm);
const searchThinking = element<HTMLInputElement>('[name="disableThinking"]', searchForm);
const searchRemove = element<HTMLButtonElement>("#polza-remove");
const searchStatus = element("#polza-status");
const polzaSearchKey = settingsPrefix + "polzaWebSearch";
const settingsForms = [...document.querySelectorAll<HTMLElement>("[data-live-preferences]")];
const toolForm = element("#settings-tools");
const toolList = element("#tool-list");
const mcpForm = element("#settings-mcp");
const mcpList = element("#mcp-list");
const mcpTemplate = element<HTMLTemplateElement>("#mcp-server-template");
const mcpAdd = element<HTMLButtonElement>("#mcp-add");
const mcpIssues:Record<string,[string,string]> = {
  AUTHORIZATION_REQUIRED:["Authorization required", "This MCP server requires a token and a matching authorization profile. Ask the stand administrator for the profile name."],
  ACCESS_DENIED:["Access denied", "The MCP server denied access. Ask the stand administrator to check the token permissions."],
  UNAVAILABLE:["Could not connect", "Could not establish an MCP session. Check the URL and confirm that the server is reachable from Souz."],
};
const timeZonePicker = element<HTMLSelectElement>("#tester-zone");
const messagesForm = element("#settings-messages");
const featureFields = messagesForm.querySelectorAll<HTMLSelectElement>("[data-server-feature]");
const featureNotice = element("#messages-feature-note");
const serverFeaturePreferences = new Map<string,boolean>();
const featurePreferenceKey = (name:string) => settingsPrefix + "feature." + name;
const providerForm = element<HTMLFormElement>("#provider-key-form");
const providerOptions = element("#provider-options");
const editingProvider = element("#editing-provider");
const providerKey = element<HTMLInputElement>("#provider-key");
const providerSave = element<HTMLButtonElement>("#provider-save");
const providerRemove = element<HTMLButtonElement>("#provider-remove");
const providerStatus = element("#provider-status");
let selectedProvider = "";
let providerKeys:string[] = [];
let savingPreferences = false;
let changingKey = false;
let changingMcp = false;
let savedTheme = document.documentElement.dataset.theme;
let draftInterfaceLanguage = "";
let savedPolzaSearch = preference("localStorage", polzaSearchKey) === "true";
let pendingPreferences = false;
settingsFooter.hidden = false;

for (const field of featureFields) {
  const saved = preference("localStorage", featurePreferenceKey(field.name));
  if (saved === "true" || saved === "false") serverFeaturePreferences.set(field.name, saved === "true");
}

export function modelAvailabilityLabel() {
  if (liveBootstrap?.models.length) return t("None");
  return t(unavailableSavedModel ? "Unavailable" : liveProblem || "Loading models…");
}

export function renderLiveSettingsLabels() {
  savedModelNotice.hidden = !unavailableSavedModel;
  element("#settings-generation").hidden = !!unavailableSavedModel;
  savedModelNotice.textContent = unavailableSavedModel
    ? t("Model “{model}” is unavailable. Choose another model.")
      .replace("{model}", () => unavailableSavedModel!)
    : "";
  const placeholder = modelPicker.querySelector('option[value=""]');
  if (placeholder) placeholder.textContent = unavailableSavedModel || liveBootstrap?.models.length
    ? t("Choose model") : liveBootstrap ? t("None") : modelAvailabilityLabel();
  const group = modelPicker.querySelector("optgroup");
  if (group) group.label = t(group.disabled ? "Unavailable models" : "Last known models");
  manualModel.textContent = t("Enter manually…");
  for (const button of providerOptions.querySelectorAll("button")) {
    const provider = button.dataset.provider!;
    const configured = providerKeys.includes(provider);
    button.setAttribute("aria-pressed", String(provider === selectedProvider));
    element("small", button).textContent = t(configured ? "Key configured" : "No key saved");
    button.classList.toggle("key-configured", configured);
  }
  editingProvider.textContent = selectedProvider ? " · " + (providerNames[selectedProvider] ?? selectedProvider) : "";
  for (const caption of mcpList.querySelectorAll<HTMLElement>("[data-mcp-caption]"))
    caption.textContent = t(caption.dataset.mcpCaption ?? "");
  for (const row of mcpList.querySelectorAll<HTMLElement>(".mcp-server")) renderMcpConnection(row);
  connections.renderStandConnections();
  renderPolzaSearchSetting();
}

function showReplacementModels(missing:string) {
  const selected = modelPicker.value;
  const manual = manualModel.isConnected && manualModel.selected;
  const {applied, previous} = connections.replacements(missing, preference("sessionStorage", lastModelsKey));
  const placeholder = new Option(t("Choose model"), "");
  placeholder.hidden = true;
  modelPicker.replaceChildren(placeholder, ...[...applied].map(([model, label]) => new Option(label, model)));
  if (previous.length) {
    const group = document.createElement("optgroup");
    group.label = t("Last known models");
    group.append(...previous.map(model => new Option(model, model)));
    modelPicker.append(group);
  }
  modelPicker.append(manualModel);
  if (manual) manualModel.selected = true;
  else modelPicker.value = applied.has(selected) || previous.includes(selected) ? selected : "";
}

function showUnavailableSavedModel(error:unknown) {
  if (errorCode(error) !== "saved_model_unavailable") return false;
  unavailableSavedModel = errorMessage(error);
  liveBootstrap = undefined;
  liveProblem = "";
  element("#live-model-settings").before(settingsFooter);
  showReplacementModels(unavailableSavedModel);
  renderLiveSettingsLabels();
  refreshSettingsControls();
  updateFeatureWarning();
  renderLaunch();
  return true;
}

let searchBusy = false;
let searchCheck:AbortController|undefined;
let searchReceipt:string|undefined;

function renderPolzaSearchSetting() {
  const available = liveBootstrap?.features.polzaWebSearch;
  const active = panelWebSearchEnabled();
  const editing = !searchForm.hidden;
  const busy = searchBusy || !!searchCheck;
  polzaSearchCard.dataset.state = available === false ? "connection-required" : active ? "active" : "inactive";
  polzaSearchState.textContent = t(available === false ? "Connection required" : active ? "Active" : "Inactive");
  polzaSearchAction.disabled = busy || changingKey || savingPreferences || (editing ? !searchReceipt : !available);
  polzaSearchAction.textContent = t(active && !editing ? "Disconnect" : "Connect");
  polzaSearchAction.classList.toggle("primary", editing || !active);
  searchConfigure.setAttribute("aria-expanded", String(editing));
  searchConfigure.disabled = searchBusy;
  searchRemove.hidden = !available;
  for (const field of searchForm.querySelectorAll<HTMLInputElement|HTMLButtonElement>("input,button")) field.disabled = busy;
}

function setSearchEnabled(enabled:boolean) {
  savedPolzaSearch = enabled;
  remember("localStorage", polzaSearchKey, String(enabled));
}

function resetSearchCheck() {
  searchReceipt = undefined;
  searchStatus.textContent = "";
  renderPolzaSearchSetting();
}

function closeSearchForm() {
  searchCheck?.abort();
  searchCheck = undefined;
  searchForm.hidden = true;
  searchForm.reset();
  resetSearchCheck();
}

function searchDraft() {
  return {modelId:searchModel.value, apiKey:searchKey.value, disableThinking:searchThinking.checked};
}

searchConfigure.onclick = () => {
  if (!searchForm.hidden) return closeSearchForm();
  searchForm.hidden = false;
  void searchSettings("GET");
};
searchForm.oninput = resetSearchCheck;
searchForm.onsubmit = async event => {
  event.preventDefault();
  if (searchBusy || searchCheck || searchForm.hidden) return;
  const check = new AbortController();
  searchCheck = check;
  resetSearchCheck();
  searchStatus.textContent = t("Running a test search…");
  try {
    const result = await api.checkSearch(searchDraft(), check.signal);
    if (check.signal.aborted) return;
    searchReceipt = result.receipt;
    searchStatus.textContent = t("Model responded.");
  } catch (error) {
    if (check.signal.aborted) return;
    const code = errorCode(error);
    searchStatus.textContent = t(code === "search_check_failed" || code === "invalid_search_settings"
      ? "Test search failed. Check the key and model support for search results with sources."
      : "Connection request failed.");
  } finally {
    if (searchCheck === check) {
      searchCheck = undefined;
      renderPolzaSearchSetting();
    }
  }
};

async function searchSettings(method:"GET"|"PUT"|"DELETE") {
  if (searchBusy || searchCheck || (method === "PUT" && !searchReceipt)) return;
  searchBusy = true;
  renderPolzaSearchSetting();
  searchStatus.textContent = method === "PUT" ? t("Saving connection…") : "";
  try {
    const data = await api.search(method, method === "PUT" ? {...searchDraft(), receipt:searchReceipt} : undefined);
    if (liveBootstrap) liveBootstrap.features.polzaWebSearch = !!data.modelId;
    if (method === "GET") {
      searchModel.value = data.modelId ?? "";
      searchThinking.checked = !!data.disableThinking;
    } else {
      setSearchEnabled(method === "PUT");
      closeSearchForm();
    }
  } catch (error) {
    const expired = errorCode(error) === "connection_check_required";
    if (expired) searchReceipt = undefined;
    searchStatus.textContent = t(expired ? "Check the connection again before saving." : "Connection request failed.");
  } finally {
    searchBusy = false;
    renderPolzaSearchSetting();
    if (method === "GET") searchModel.focus();
  }
}

polzaSearchAction.onclick = () => {
  if (polzaSearchAction.disabled) return;
  if (!searchForm.hidden) return void searchSettings("PUT");
  setSearchEnabled(!panelWebSearchEnabled());
  renderPolzaSearchSetting();
};
searchRemove.onclick = () => {
  if (confirm(t("Delete this connection?"))) void searchSettings("DELETE");
};

export function panelWebSearchEnabled() {
  return savedPolzaSearch && liveBootstrap?.features?.polzaWebSearch === true;
}

function refreshProviderControls() {
  for (const button of providerOptions.querySelectorAll("button")) button.disabled = changingKey || savingPreferences;
  providerKey.disabled = !selectedProvider || modelPicker.disabled;
  providerSave.disabled = providerKey.disabled;
  providerRemove.disabled = providerKey.disabled || !providerKeys.includes(selectedProvider);
}

function refreshSettingsControls() {
  const busy = changingKey || savingPreferences || changingMcp;
  const settingsDisabled = !liveBootstrap || busy;
  modelPicker.disabled = (!liveBootstrap && !unavailableSavedModel) || busy;
  modelAlias.disabled = modelPicker.disabled;
  for (const button of interfaceLanguageButtons) button.disabled = settingsDisabled;
  for (const form of settingsForms) {
    element<HTMLFieldSetElement>("fieldset", form).disabled = settingsDisabled;
  }
  element<HTMLSelectElement>("#settings-general [data-theme-picker]").disabled = settingsDisabled;
  refreshProviderControls();
  renderPolzaSearchSetting();
  updateMcpEditor();
  syncWorkspaceSelects(settingsView);
  refreshSettingsFooter();
}

export function selectedLiveModel() {
  const model = liveBootstrap?.settings.defaultModel;
  return model && modelAvailable(model) ? model : "";
}

function modelAvailable(model:string) {
  return !!liveBootstrap?.models.some(entry => entry.model === model);
}

export function canLaunchLive(model:string) {
  return modelAvailable(model) && !changingKey && !savingPreferences;
}

export function renderModelNotice(notice:HTMLElement, mode:"chat"|"scenario", model:string|undefined, busy:boolean) {
  let message = "";
  if (!busy && liveBootstrap && model && !modelAvailable(model)) {
    const label = mode === "chat"
      ? "Model “{model}” is unavailable. Start a new chat to choose another model."
      : "Model “{model}” is unavailable. Return to the scenario to start a new run.";
    message = t(label).replace("{model}", () => modelLabel(model));
  } else if (!busy && liveProblem) {
    message = t(liveProblem === "Unavailable" && mode === "scenario"
      ? "No model is available to run this scenario." : liveProblem);
  } else if (!busy && mode === "scenario" && !model && liveBootstrap?.models.length && !selectedLiveModel()) {
    message = t("Choose a primary model in Settings → Model to run this scenario.");
  }
  notice.hidden = !message;
  if (notice.textContent !== message) notice.textContent = message;
}

function updateLiveBootstrap(bootstrap:Bootstrap) {
  const prior = liveBootstrap?.settings;
  const draftModel = prior && modelPicker.value !== selectedLiveModel() ? modelPicker.value : null;
  const preserveLanguage = prior && draftInterfaceLanguage !== prior.interfaceLanguage;
  liveBootstrap = bootstrap;
  if (unavailableSavedModel) settingsView.append(settingsFooter);
  unavailableSavedModel = undefined;
  modelAlias.value = "";
  // Bootstrap is the only catalog and can fail when a saved alias is removed.
  remember("sessionStorage", lastModelsKey, bootstrap.models.filter(item => !item.label).map(item => item.model).join("\n"));
  applySavedInterfaceLanguage(bootstrap.settings.interfaceLanguage, preserveLanguage);
  rememberFeaturePreferences(bootstrap.settings);
  liveProblem = bootstrap.models.length ? "" : "Unavailable";
  for (const {model, label} of bootstrap.models) {
    if (label) modelLabels.set(model, label);
  }
  const defaultModel = selectedLiveModel();
  const available = bootstrap.models.map(({model}) => new Option(modelLabel(model), model));
  if (!defaultModel) {
    const placeholder = new Option("", "");
    placeholder.hidden = true;
    available.unshift(placeholder);
  }
  modelPicker.replaceChildren(...available);
  if (bootstrap.unavailableModels.length) {
    const group = document.createElement("optgroup");
    group.disabled = true;
    group.append(...bootstrap.unavailableModels.map((model) => new Option(model, model)));
    modelPicker.append(group);
  }
  modelPicker.value = draftModel && modelAvailable(draftModel) ? draftModel : defaultModel;
  if (!prior) {
    settingsForms.forEach(showPreferences);
    mcpList.replaceChildren();
    for (const [id, server] of Object.entries(bootstrap.settings.mcp)) addMcpServer(id, server);
  }
  renderLiveSettingsLabels();
  refreshSettingsControls();
  updateFeatureWarning();
  renderLaunch();
  if (!statisticsView.hidden) renderAnalysis();
}

function rememberFeaturePreferences(settings:Settings, changes:Partial<Settings> = {}) {
  for (const field of featureFields) {
    const {name} = field;
    if (!isFeature(name)) continue;
    const value = liveBootstrap?.features[name] === false ? changes[name] : settings[name];
    if (typeof value !== "boolean") continue;
    serverFeaturePreferences.set(name, value);
    remember("localStorage", featurePreferenceKey(name), String(value));
  }
}

function applySavedInterfaceLanguage(next:string, preserveDraft = false) {
  if (next !== "en" && next !== "ru") return;
  if (savedInterfaceLanguage !== next) saveInterfaceLanguage(next);
  if (!preserveDraft) {
    draftInterfaceLanguage = next;
    if (language !== next) setReviewLanguage(next);
  }
}

function changeInterfaceLanguage(next:string) {
  if (!liveBootstrap || savingPreferences || changingKey || draftInterfaceLanguage === next) return;
  draftInterfaceLanguage = next;
  setReviewLanguage(next);
  refreshSettingsFooter(true);
}

function isFeature(name?:string):name is "showToolEvents"|"streamingMessages" {
  return name === "showToolEvents" || name === "streamingMessages";
}
function updateFeatureWarning() {
  for (const warning of featureNotice.querySelectorAll<HTMLElement>("[data-feature-warning]")) {
    const name = warning.dataset.featureWarning;
    const field = [...featureFields].find((item) => item.name === name);
    warning.hidden = !isFeature(name) || liveBootstrap?.features[name] !== false || field?.value !== "true";
  }
  featureNotice.hidden = !featureNotice.querySelector("p:not([hidden])");
}

type Field = HTMLInputElement|HTMLSelectElement|HTMLTextAreaElement;
function preferenceValue(field:Field, settings:Settings) {
  const name = field.name;
  if (isFeature(name) && liveBootstrap?.features[name] === false)
    return serverFeaturePreferences.get(name) ?? settings[name];
  if (Object.hasOwn(settings, name)) return settings[name as keyof Settings];
}

function populateTimeZones() {
  const localZone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  const shortcuts = new Set([...timeZonePicker.options].map(({value}) => value));
  if (localZone && !shortcuts.has(localZone)) {
    timeZonePicker.add(new Option(localZone, localZone));
    shortcuts.add(localZone);
  }
  const regions = new Map<string,HTMLOptGroupElement>();
  for (const timeZone of Intl.supportedValuesOf?.("timeZone") ?? []) {
    if (shortcuts.has(timeZone)) continue;
    const region = timeZone.split("/")[0];
    if (!regions.has(region)) {
      const group = document.createElement("optgroup");
      group.label = region;
      regions.set(region, group);
    }
    regions.get(region)!.append(new Option(timeZone, timeZone));
  }
  timeZonePicker.append(...regions.values());
}

function showPreferences(form:HTMLElement) {
  const {settings} = liveBootstrap!;
  for (const field of form.querySelectorAll<Field>("[name]")) {
    const value = preferenceValue(field, settings);
    if (field instanceof HTMLInputElement && field.type === "checkbox") field.checked = value === true;
    else {
      const savedValue = value == null ? "" : String(value);
      if (field instanceof HTMLSelectElement && field.hasAttribute("data-preserve-saved-option")) {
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
  if (!liveBootstrap) return;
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
  element("#tool-actions").hidden = !names.length;
  element("#tools-empty").hidden = !!names.length;
}

function updateMcpEditor() {
  element("#mcp-empty").hidden = !!mcpList.children.length;
  element<HTMLFieldSetElement>("fieldset", mcpForm).disabled = !liveBootstrap || changingMcp || changingKey || savingPreferences;
  mcpAdd.disabled = mcpList.children.length >= 64;
}

function renderMcpConnection(row:HTMLElement) {
  const state = row.dataset.state ?? "";
  const active = state === "active";
  const pending = state === "checking";
  const issue = mcpIssues[state];
  element("[data-mcp-status]", row).textContent = t(issue?.[0] ??
    (active ? "Active" : pending ? "Checking MCP connection…" : "Inactive"));
  const action = element<HTMLButtonElement>("[data-mcp-connect]", row);
  action.textContent = t(active ? "Disconnect" : "Connect");
  action.classList.toggle("primary", !active);
  for (const field of row.querySelectorAll("input")) field.readOnly = active;
  const warning = element("[data-mcp-warning]", row);
  const detail = row.dataset.warning || issue?.[1];
  warning.hidden = !detail;
  warning.textContent = detail ? t(detail) : "";
}

function addMcpServer(id = "", server:Partial<Settings["mcp"][string]> = {}) {
  const row = cloneRow(mcpTemplate);
  element<HTMLInputElement>("[data-mcp-id]", row).value = id;
  element<HTMLInputElement>("[data-mcp-description]", row).value = server.description ?? "";
  element<HTMLInputElement>("[data-mcp-url]", row).value = server.url ?? "";
  element<HTMLInputElement>("[data-mcp-auth-profile]", row).value = server.authProfile ?? "";
  row.dataset.savedId = id;
  row.dataset.state = server.enabled && server.url ? "active" : "inactive";
  for (const caption of row.querySelectorAll<HTMLElement>("[data-mcp-caption]")) {
    caption.dataset.mcpCaption = caption.textContent;
    caption.textContent = t(caption.dataset.mcpCaption ?? "");
  }
  renderMcpConnection(row);
  mcpList.append(row);
  return row;
}

function mcpServerDraft(row:HTMLElement) {
  for (const field of row.querySelectorAll("input")) validateSettingsField(field);
  const serverId = element<HTMLInputElement>("[data-mcp-id]", row).value.trim();
  if ([...mcpList.children].some((other) => other !== row && element<HTMLInputElement>("[data-mcp-id]", other).value.trim() === serverId))
    throw new Error("Server IDs must be unique.");
  const authProfile = element<HTMLInputElement>("[data-mcp-auth-profile]", row).value.trim();
  const oauthProvider = liveBootstrap?.settings.mcp[row.dataset.savedId ?? ""]?.oauthProvider;
  return {serverId, server:{
    enabled:true,
    description:element<HTMLInputElement>("[data-mcp-description]", row).value.trim(),
    url:element<HTMLInputElement>("[data-mcp-url]", row).value.trim(),
    ...(authProfile && {authProfile}),
    ...(oauthProvider && !authProfile && {oauthProvider}),
  }};
}

async function saveMcpServer(originalId:string, serverId = originalId, server?:Settings["mcp"][string]) {
  const {settings} = await api.bootstrap();
  const current = new Map(Object.entries(settings.mcp ?? {}));
  if (originalId && JSON.stringify(current.get(originalId)) !== JSON.stringify(liveBootstrap!.settings.mcp?.[originalId]))
    throw new Error("MCP settings changed. Refresh the page and try again.");
  if (server && serverId !== originalId && current.has(serverId))
    throw new Error("Server IDs must be unique.");
  if (originalId) current.delete(originalId);
  if (server) current.set(serverId, server);
  const {settings:saved} = await api.save({mcp:Object.fromEntries(current)});
  liveBootstrap!.settings.mcp = saved.mcp;
}

async function changeMcpConnection(row:HTMLElement, remove:boolean) {
  const originalId = row.dataset.savedId ?? "";
  const previous = row.dataset.state;
  const disconnect = previous === "active" && !remove;
  let draft;
  if (!remove && !disconnect) {
    try { draft = mcpServerDraft(row); }
    catch (error) {
      row.dataset.warning = errorMessage(error);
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
      const {status} = await api.checkMcp(draft);
      if (status !== "AVAILABLE") {
        row.dataset.state = Object.hasOwn(mcpIssues, status) ? status : "UNAVAILABLE";
        return;
      }
      await saveMcpServer(originalId, draft.serverId, draft.server);
      row.dataset.savedId = draft.serverId;
      row.dataset.state = "active";
    } else if (disconnect) {
      await saveMcpServer(originalId, originalId, {...liveBootstrap!.settings.mcp[originalId], enabled:false});
      row.dataset.state = "inactive";
    } else {
      if (originalId) await saveMcpServer(originalId);
      row.remove();
    }
  } catch (error) {
    row.dataset.state = draft ? "UNAVAILABLE" : previous;
    row.dataset.warning = errorCode(error) === "not_found" && draft
      ? "This version of Souz cannot check MCP connections." : errorMessage(error);
  } finally {
    changingMcp = false;
    renderMcpConnection(row);
    refreshSettingsControls();
    (row.isConnected ? element<HTMLButtonElement>("[data-mcp-connect]", row) : mcpAdd).focus({preventScroll:true});
  }
}

function validateSettingsField(field:Field) {
  if (field.validity.valid) return;
  const panel = field.closest<HTMLElement>("[data-settings-panel]");
  settingsCategoryButtons.find((button) => button.dataset.settingsSection === panel?.dataset.settingsPanel)?.click();
  field.reportValidity();
  throw new Error("Review the highlighted field.");
}

function collectPreferences(form:HTMLElement, validate = false) {
  const {settings} = liveBootstrap!;
  const changes:Record<string,unknown> = {};
  for (const field of form.querySelectorAll<Field>("[name]")) {
    let value:string|boolean|number = field.value.trim();
    if (field instanceof HTMLInputElement && field.type === "checkbox") value = field.checked;
    else if (field instanceof HTMLInputElement && field.type === "number") value = field.valueAsNumber;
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
    const enabledTools = [...toolList.querySelectorAll<HTMLInputElement>("input:checked")].map((input) => input.value);
    if (JSON.stringify(enabledTools) !== JSON.stringify([...(settings.enabledTools ?? [])].sort()))
      changes.enabledTools = enabledTools;
  }
  return changes;
}

function workspaceChanges(validate = false) {
  if (!liveBootstrap) {
    const model = manualModel.selected ? modelAlias.value.trim() : modelPicker.value;
    return unavailableSavedModel && model ? {defaultModel:model} : {};
  }
  const changes:Record<string,unknown> = {};
  for (const form of settingsForms) Object.assign(changes, collectPreferences(form, validate));
  if (draftInterfaceLanguage !== liveBootstrap.settings.interfaceLanguage) changes.interfaceLanguage = draftInterfaceLanguage;
  if (modelPicker.value && modelPicker.value !== selectedLiveModel()) changes.defaultModel = modelPicker.value;
  return settingsPatch.parse(changes);
}

function preventUnsavedReload(event:BeforeUnloadEvent) {
  event.preventDefault();
  event.returnValue = "";
}

function refreshSettingsFooter(edited = false) {
  modelAliasRow.hidden = !unavailableSavedModel || !manualModel.selected;
  const generalChanged = !!liveBootstrap && (savedTheme !== document.documentElement.dataset.theme ||
    draftInterfaceLanguage !== liveBootstrap.settings.interfaceLanguage);
  languageThemeNote.hidden = !generalChanged;
  let dirty = savingPreferences && pendingPreferences;
  if (!savingPreferences) {
    try {
      dirty = generalChanged || !!Object.keys(workspaceChanges()).length;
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
  const {providers, configured} = await api.keys();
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
  refreshProviderControls();
}

async function loadLiveOwner() {
  element("#tester-id").textContent = liveOwner;
  try {
    const [bootstrap] = await Promise.all([api.bootstrap(), api.testers().then(({items}) => {
      const testerName = element("#tester-name");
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
  } catch (error) {
    if (!showUnavailableSavedModel(error)) {
      liveProblem = "Could not connect to Souz.";
      testerStatus.textContent = t(liveProblem) + " · " + errorMessage(error);
      settingsStatus.textContent = testerStatus.textContent;
      renderLiveSettingsLabels();
      refreshSettingsControls();
      renderLaunch();
    }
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
  if (hasActiveRuns()) {
    testerSelect.value = liveOwner;
    testerStatus.textContent = t("Finish or stop active runs before switching testers.");
    return false;
  }
  return true;
}

function switchTester(owner:string) {
  if (!owner || owner === liveOwner || !canSwitchTester()) return;
  const url = new URL(location.href);
  url.searchParams.set("owner", owner);
  url.searchParams.set("settings", "user");
  url.hash = "settings";
  location.assign(url.href);
}

testerSelect.onchange = () => switchTester(testerSelect.value);
function restoreTesterSection() {
  const url = new URL(location.href);
  const section = url.searchParams.get("settings");
  const button = settingsCategoryButtons.find((item) => item.dataset.settingsSection === section);
  if (!button) return;
  button.click();
  url.searchParams.delete("settings");
  history.replaceState(null, "", url);
}
export function savePanelTheme() {
  savedTheme = document.documentElement.dataset.theme;
  remember("localStorage", themeKey, savedTheme ?? "light");
}

async function savePreferences() {
  if (settingsSave.disabled) return;
  let changes;
  try {
    changes = workspaceChanges(true);
  } catch (error) {
    settingsStatus.textContent = t(errorMessage(error));
    return;
  }
  savingPreferences = true;
  refreshSettingsControls();
  renderLaunch();
  settingsStatus.textContent = "";
  try {
    if (Object.keys(changes).length) {
      const {settings:saved} = await api.save(changes);
      if (!liveBootstrap) {
        try {
          updateLiveBootstrap(await api.bootstrap());
          settingsStatus.textContent = t("Settings saved.");
        } catch (error) {
          if (!showUnavailableSavedModel(error)) {
            unavailableSavedModel = undefined;
            liveProblem = "Could not connect to Souz.";
            modelPicker.replaceChildren(new Option("", ""));
            renderLiveSettingsLabels();
            settingsStatus.textContent = t("Model saved. Reload the page to refresh settings.");
          }
        }
        return;
      }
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
    if (unavailableSavedModel && errorCode(error) === "invalid_request")
      settingsStatus.textContent = t("Unknown or unavailable model. Choose another model or check its alias.");
    else if (!showUnavailableSavedModel(error))
      settingsStatus.textContent = t("Could not save settings.") + " · " + t(errorMessage(error));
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
  modelAlias.value = "";
  if (liveBootstrap) {
    applySavedInterfaceLanguage(liveBootstrap.settings.interfaceLanguage);
    applyTheme(savedTheme);
    settingsForms.forEach(showPreferences);
  }
  refreshSettingsFooter(true);
};
window.addEventListener("storage", (event) => {
  if (event.key === polzaSearchKey) {
    savedPolzaSearch = event.newValue === "true";
    renderPolzaSearchSetting();
    return;
  }
  if (event.key !== themeKey) return;
  const keepPreview = document.documentElement.dataset.theme !== savedTheme;
  savedTheme = event.newValue && themes.includes(event.newValue) ? event.newValue : "light";
  if (!keepPreview) applyTheme(savedTheme);
  refreshSettingsFooter();
});
for (const event of ["input", "change"]) {
  settingsView.addEventListener(event, (e) => {
    if (!(e.target instanceof Element ? e.target.closest<HTMLElement>("[data-live-preferences], #workspace-model, #model-alias, [data-theme-picker]") : null)) return;
    refreshSettingsFooter(true);
  });
}
for (const field of featureFields) field.addEventListener("change", updateFeatureWarning);

element<HTMLButtonElement>("#tool-all").onclick = () => {
  for (const tool of toolList.querySelectorAll("input")) tool.checked = true;
  refreshSettingsFooter(true);
};
element<HTMLButtonElement>("#tool-none").onclick = () => {
  for (const tool of toolList.querySelectorAll("input")) tool.checked = false;
  refreshSettingsFooter(true);
};
mcpAdd.onclick = () => {
  const row = addMcpServer();
  updateMcpEditor();
  element<HTMLInputElement>("[data-mcp-id]", row).focus();
};
mcpList.onclick = (event) => {
  const action = (event.target instanceof Element ? event.target.closest<HTMLElement>("[data-mcp-connect], [data-mcp-remove]") : null);
  if (action && !action.matches(":disabled"))
    void changeMcpConnection(action.closest<HTMLElement>(".mcp-server")!, action.hasAttribute("data-mcp-remove"));
};
mcpList.oninput = (event) => {
  const row = (event.target instanceof Element ? event.target.closest<HTMLElement>(".mcp-server") : null);
  if (!row || row.dataset.state === "active") return;
  row.dataset.state = "inactive";
  delete row.dataset.warning;
  renderMcpConnection(row);
};

providerOptions.onclick = (event) => {
  const button = (event.target instanceof Element ? event.target.closest<HTMLElement>("[data-provider]") : null);
  if (!button || button.dataset.provider === selectedProvider) return;
  selectedProvider = button.dataset.provider!;
  providerKey.value = "";
  providerStatus.textContent = "";
  renderLiveSettingsLabels();
  refreshSettingsControls();
};

async function changeProviderKey(method:"PUT"|"DELETE") {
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
    const {configured} = await api.changeKey(provider, method, body);
    providerKeys = providerKeys.filter((key) => key !== provider);
    if (configured) providerKeys.push(provider);
    providerStatus.textContent = t(configured ? "Key saved." : "Key removed.");
    try {
      updateLiveBootstrap(await api.bootstrap());
    } catch (error) {
      if (!showUnavailableSavedModel(error))
        providerStatus.textContent += " " + t("Could not connect to Souz.");
    }
  } catch (error) {
    providerStatus.textContent = t("Could not change the key.") + " · " + errorMessage(error);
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
export function setupSettings(render:()=>void, changeLanguage:(next:string)=>void, busy:()=>boolean) {
  renderLaunch = render;
  setReviewLanguage = changeLanguage;
  hasActiveRuns = busy;
  for (const button of interfaceLanguageButtons)
    button.onclick = () => changeInterfaceLanguage(button.dataset.lang!);
  modelPicker.replaceChildren(new Option("", ""));
  populateTimeZones();
  renderLiveSettingsLabels();
  refreshSettingsControls();
  restoreSettingsCategory();
  restoreTesterSection();
}

export function loadSettings() {
  void loadLiveOwner();
  void connections.loadStandConnections().catch(() => {});
}
