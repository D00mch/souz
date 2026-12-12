"use strict";

const standSection = document.querySelector("#stand-connections");
const standList = document.querySelector("#stand-connection-list");
const standStatus = document.querySelector("#stand-connection-status");
const standAdd = document.querySelector("#stand-connection-add");
const standForm = document.querySelector("#stand-connection-form");
const standFormStatus = document.querySelector("#stand-connection-form-status");
const standCheck = document.querySelector("#stand-connection-check");
const standSubmit = document.querySelector("#stand-connection-submit");
const standCheckStatus = document.querySelector("#stand-connection-check-status");
const standPath = "stand-connections";
const standIssues = {
  invalid_url: "Enter the API base URL without /chat/completions, query parameters or credentials.",
  https_required: "Use HTTPS or ask the operator to allow this local model URL.",
  invalid_model: "Enter a model ID without spaces.",
  invalid_key: "Enter the provider API key.",
  provider_key_rejected: "The provider rejected the API key (401).",
  provider_access_denied: "The provider denied access to the model (403).",
  provider_balance: "Insufficient balance or spending limit reached.",
  provider_model_missing: "Model or route not found. Check the model ID and the API base URL.",
  provider_rate_limit: "The provider rate limit was reached. Try again later.",
  provider_unavailable: "The provider is temporarily unavailable.",
  provider_timeout: "The provider did not answer in time.",
  provider_unreachable: "Could not connect to the API.",
  provider_rejected: "The provider rejected the request. Check the model ID and parameters.",
  provider_invalid_response: "The response did not match OpenAI Chat Completions.",
  connections_disabled: "Connections are managed by the server configuration.",
  connection_in_progress: "Connections are temporarily unavailable. Try again shortly.",
  connection_not_found: "Connection not found.",
  connection_limit: "The connection limit has been reached.",
  connection_check_required: "Check the connection again before saving.",
};
let standItems = [];
let editingStandConnection;
let standBusy = false;
let standCheckReceipt;
let standState;
let standPoll;
let standLoadNumber = 0;
let standRevision;

function renderStandConnections() {
  standList.replaceChildren(...standItems.map((item) => {
    const row = document.createElement("li");
    const label = document.createElement("span");
    const title = document.createElement("strong");
    title.textContent = item.modelId;
    const endpoint = document.createElement("small");
    endpoint.textContent = item.baseUrl;
    label.append(title, endpoint);
    const actions = document.createElement("div");
    actions.className = "settings-actions";
    if (item.pendingRemoval) {
      const removal = document.createElement("small");
      removal.textContent = t("Removal pending");
      label.append(removal);
    } else {
      for (const [action, caption] of [["check", "Check access"], ["edit", "Edit connection"], ["delete", "Delete"]]) {
        const button = document.createElement("button");
        button.type = "button";
        button.dataset.action = action;
        button.dataset.id = item.id;
        button.textContent = t(caption);
        actions.append(button);
      }
      row.append(label, actions);
    }
    if (item.pendingRemoval) row.append(label);
    if (item.pending) {
      const notice = document.createElement("p");
      notice.className = "notice";
      notice.textContent = t("Souz must be restarted.");
      if (standState.failed) notice.textContent += " " + t("The previous configuration is still active.");
      row.append(notice);
    }
    return row;
  }));
  syncStandListControls();
}

async function loadStandConnections(retries = 40) {
  clearTimeout(standPoll);
  const loadNumber = ++standLoadNumber;
  const owner = liveOwner;
  let poll = true;
  try {
    const state = await liveApi(standPath);
    if (loadNumber !== standLoadNumber) return;
    if (state.enabled && !state.pending) {
      if (standRevision !== undefined && standRevision !== state.loadedRevision) {
        try {
          const bootstrap = await liveApi("bootstrap");
          if (loadNumber !== standLoadNumber || owner !== liveOwner) return;
          updateLiveBootstrap(bootstrap);
        } catch (error) {
          if (loadNumber !== standLoadNumber || owner !== liveOwner) return;
          if (!showUnavailableSavedModel(error)) throw error;
        }
      }
      standRevision = state.loadedRevision;
    } else if (state.pending && standRevision === undefined) {
      standRevision = null;
    }
    const changed = state.busy !== standState?.busy || state.failed !== standState?.failed ||
      JSON.stringify(state.items) !== JSON.stringify(standItems);
    standState = state;
    standItems = state.items;
    standSection.hidden = !state.enabled;
    renderPolzaSearchSetting();
    if (changed) renderStandConnections();
    poll = state.pending || state.busy;
  } finally {
    if (poll && retries > 0 && loadNumber === standLoadNumber)
      standPoll = setTimeout(() => { void loadStandConnections(retries - 1).catch(() => {}); }, 15_000);
  }
}

function openStandConnection(item) {
  editingStandConnection = item?.id;
  standForm.reset();
  standFormStatus.textContent = "";
  standStatus.textContent = "";
  clearStandCheck();
  if (item) {
    standForm.elements.baseUrl.value = item.baseUrl;
    standForm.elements.modelId.value = item.modelId;
    standForm.elements.disableThinking.checked = item.disableThinking;
  }
  standForm.hidden = false;
  syncStandListControls();
  standForm.elements.baseUrl.focus();
}

function closeStandConnection() {
  standForm.hidden = true;
  standForm.reset();
  clearStandCheck();
  editingStandConnection = undefined;
  syncStandListControls();
}

function focusStandConnection(id) {
  const edit = [...standList.querySelectorAll('[data-action="edit"]:enabled')]
    .find((button) => button.dataset.id === id);
  (edit ?? standAdd).focus();
}

function syncStandListControls() {
  standAdd.hidden = !standForm.hidden;
  standAdd.disabled = standBusy || standState?.busy;
  for (const button of standList.querySelectorAll("button"))
    button.disabled = standAdd.disabled || !standForm.hidden;
}

function setStandBusy(busy) {
  standBusy = busy;
  syncStandListControls();
  for (const field of standForm.elements) field.disabled = busy;
  standSubmit.disabled = busy || !standCheckReceipt;
}

function clearStandCheck() {
  standCheckReceipt = undefined;
  standSubmit.disabled = true;
  standCheckStatus.textContent = "";
}

function standDraft() {
  const data = new FormData(standForm);
  return {
    baseUrl:data.get("baseUrl"), modelId:data.get("modelId"), apiKey:data.get("apiKey"),
    disableThinking:data.has("disableThinking"),
  };
}

standCheck.onclick = async () => {
  if (standBusy || !standForm.reportValidity()) return;
  const draft = standDraft();
  clearStandCheck();
  standFormStatus.textContent = "";
  setStandBusy(true);
  standCheckStatus.textContent = t("Checking access…");
  try {
    const result = await liveApi(standPath + "/check", "POST", draft);
    standCheckReceipt = result.receipt;
    standCheckStatus.textContent = t(result.receipt ? "Model responded."
      : standIssues[result.issue] ?? "Connection request failed.");
  } catch {
    standCheckStatus.textContent = t("Connection request failed.");
  } finally {
    setStandBusy(false);
  }
};

async function runStandAction(method, id, body, check = false) {
  if (standBusy) return;
  const editing = !standForm.hidden;
  const status = editing ? standFormStatus : standStatus;
  setStandBusy(true);
  status.textContent = t(check ? "Checking access…" : "Saving connection…");
  try {
    const path = standPath + (id ? "/" + id : "") + (check ? "/check" : "");
    const result = await liveApi(path, method, body);
    if (result.issue) {
      if (result.issue === "connection_check_required") clearStandCheck();
      status.textContent = t(standIssues[result.issue] ?? "Connection request failed.");
      return;
    }
    if (check) {
      status.textContent = t("Model responded.");
      return;
    }
    if (editing) closeStandConnection();
    standStatus.textContent = t(method === "DELETE" ? "Removal saved." : "Connection saved.");
    await loadStandConnections().catch(() => {});
  } catch {
    status.textContent = t("Connection request failed.");
  } finally {
    setStandBusy(false);
    if (editing && standForm.hidden) focusStandConnection(id);
  }
}

standAdd.onclick = () => openStandConnection();
const standCancel = document.querySelector("#stand-connection-cancel");
standCancel.onclick = () => {
  const id = editingStandConnection;
  closeStandConnection();
  focusStandConnection(id);
};
standForm.addEventListener("keydown", (event) => {
  if (event.key === "Escape") {
    event.preventDefault();
    standCancel.click();
  }
});
standForm.addEventListener("input", () => {
  clearStandCheck();
  standFormStatus.textContent = "";
});
standForm.onsubmit = (event) => {
  event.preventDefault();
  if (!standCheckReceipt) return;
  void runStandAction(editingStandConnection ? "PUT" : "POST", editingStandConnection,
    {...standDraft(), receipt:standCheckReceipt});
};
standList.onclick = (event) => {
  const button = event.target.closest("[data-action]");
  if (!button || button.disabled) return;
  const item = standItems.find(({id}) => id === button.dataset.id);
  if (!item) return;
  if (button.dataset.action === "check") void runStandAction("POST", item.id, undefined, true);
  if (button.dataset.action === "edit") openStandConnection(item);
  if (button.dataset.action === "delete" && confirm(t("Delete this connection?")))
    void runStandAction("DELETE", item.id);
};
for (const button of settingsCategoryButtons) {
  if (!["model", "skills"].includes(button.dataset.settingsSection)) continue;
  button.addEventListener("click", () => { void loadStandConnections().catch(() => {}); });
}
void liveWorkspaceReady.then(() => loadStandConnections()).catch(() => {});
