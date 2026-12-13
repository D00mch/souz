import { api } from "./context.ts";
import { element } from "./dom.ts";
import { connectionRefresh, replacementModels } from "./refresh.ts";
import { type Bootstrap, type ConnectionDraft, type ConnectionState } from "../../shared/panel.ts";
import { settingsCategoryButtons } from "./workspace.ts";
import { t } from "./locale.ts";

const standSection = element("#stand-connections");
const standList = element("#stand-connection-list");
const standStatus = element("#stand-connection-status");
const standAdd = element<HTMLButtonElement>("#stand-connection-add");
const standForm = element<HTMLFormElement>("#stand-connection-form");
const standFormStatus = element("#stand-connection-form-status");
const standCheck = element<HTMLButtonElement>("#stand-connection-check");
const standSubmit = element<HTMLButtonElement>("#stand-connection-submit");
const standCheckStatus = element("#stand-connection-check-status");

const standIssues:Record<string,string> = {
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
type Item = ConnectionState["items"][number];

export function setupConnections(updateLiveBootstrap:(data:Bootstrap)=>void,
  showUnavailableSavedModel:(error:unknown)=>boolean, onConnectionsChanged:()=>void) {
  let editingStandConnection:string|undefined;
  let standBusy = false;
  let standCheckReceipt:string|undefined;
  let standState:ConnectionState|undefined;
  let standRevision:string|null|undefined;

  function renderStandConnections() {
    standList.replaceChildren(...(standState?.items ?? []).map((item) => {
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
        row.append(actions);
      }
      row.prepend(label);
      if (item.pending) {
        const notice = document.createElement("p");
        notice.className = "notice";
        notice.textContent = t("Souz must be restarted.");
        if (standState?.failed) notice.textContent += " " + t("The previous configuration is still active.");
        row.append(notice);
      }
      return row;
    }));
    syncStandListControls();
  }

  const loadStandConnections = connectionRefresh(async current => {
    const state = await api.connections();
    if (!current()) return false;
    if (state.enabled && !state.pending) {
      if (standRevision !== undefined && standRevision !== state.loadedRevision) {
        try {
          const bootstrap = await api.bootstrap();
          if (!current()) return false;
          updateLiveBootstrap(bootstrap);
        } catch (error) {
          if (!current()) return false;
          if (!showUnavailableSavedModel(error)) throw error;
        }
      }
      standRevision = state.loadedRevision;
    } else if (state.pending && standRevision === undefined) standRevision = null;
    const changed = state.busy !== standState?.busy || state.failed !== standState?.failed ||
      JSON.stringify(state.items) !== JSON.stringify(standState?.items);
    standState = state;
    standSection.hidden = !state.enabled;
    if (changed) {
      renderStandConnections();
      onConnectionsChanged();
    }
    return !!(state.pending || state.busy);
  });

  function openStandConnection(item?:Item) {
    editingStandConnection = item?.id;
    standForm.reset();
    standFormStatus.textContent = "";
    standStatus.textContent = "";
    clearStandCheck();
    if (item) {
      element<HTMLInputElement>('[name="baseUrl"]', standForm).value = item.baseUrl;
      element<HTMLInputElement>('[name="modelId"]', standForm).value = item.modelId;
      element<HTMLInputElement>('[name="disableThinking"]', standForm).checked = item.disableThinking;
    }
    standForm.hidden = false;
    syncStandListControls();
    element<HTMLInputElement>('[name="baseUrl"]', standForm).focus();
  }

  function closeStandConnection() {
    standForm.hidden = true;
    standForm.reset();
    clearStandCheck();
    editingStandConnection = undefined;
    syncStandListControls();
  }

  function focusStandConnection(id?:string) {
    const edit = [...standList.querySelectorAll<HTMLButtonElement>('[data-action="edit"]:enabled')]
      .find((button) => button.dataset.id === id);
    (edit ?? standAdd).focus();
  }

  function syncStandListControls() {
    standAdd.hidden = !standForm.hidden;
    standAdd.disabled = standBusy || !!standState?.busy;
    for (const button of standList.querySelectorAll("button"))
      button.disabled = standAdd.disabled || !standForm.hidden;
  }

  function setStandBusy(busy:boolean) {
    standBusy = busy;
    syncStandListControls();
    for (const field of standForm.querySelectorAll<HTMLInputElement|HTMLButtonElement>("input, button")) field.disabled = busy;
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
      baseUrl:String(data.get("baseUrl") ?? ""), modelId:String(data.get("modelId") ?? ""), apiKey:String(data.get("apiKey") ?? ""),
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
      const result = await api.connection("/check", "POST", draft);
      standCheckReceipt = result.receipt;
      standCheckStatus.textContent = t(result.receipt ? "Model responded."
        : standIssues[result.issue ?? ""] ?? "Connection request failed.");
    } catch {
      standCheckStatus.textContent = t("Connection request failed.");
    } finally {
      setStandBusy(false);
    }
  };

  async function runStandAction(method:"PUT"|"POST"|"DELETE", id?:string, body?:ConnectionDraft, check = false) {
    if (standBusy) return;
    const editing = !standForm.hidden;
    const status = editing ? standFormStatus : standStatus;
    setStandBusy(true);
    status.textContent = t(check ? "Checking access…" : "Saving connection…");
    try {
      const path = (id ? "/" + id : "") + (check ? "/check" : "");
      const result = await api.connection(path, method, body);
      if (result.issue) {
        if (result.issue === "connection_check_required") clearStandCheck();
        status.textContent = t(standIssues[result.issue ?? ""] ?? "Connection request failed.");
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
  const standCancel = element<HTMLButtonElement>("#stand-connection-cancel");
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
    const button = (event.target instanceof Element ? event.target.closest<HTMLButtonElement>("[data-action]") : null);
    if (!button || button.disabled) return;
    const item = standState?.items.find(({id}) => id === button.dataset.id);
    if (!item) return;
    if (button.dataset.action === "check") void runStandAction("POST", item.id, undefined, true);
    if (button.dataset.action === "edit") openStandConnection(item);
    if (button.dataset.action === "delete" && confirm(t("Delete this connection?")))
      void runStandAction("DELETE", item.id);
  };
  for (const button of settingsCategoryButtons) {
    if (!["model", "skills"].includes(button.dataset.settingsSection ?? "")) continue;
    button.addEventListener("click", () => { void loadStandConnections().catch(() => {}); });
  }
  return {renderStandConnections, loadStandConnections, enabled:() => standState?.enabled,
    replacements:(missing:string, lastCatalog:string|null) => replacementModels(standState?.items ?? [], missing, lastCatalog)};
}
