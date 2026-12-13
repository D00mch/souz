import { api, liveOwner, storage, reloading, preference } from "./context.ts";
import { element } from "./dom.ts";
import { isTerminal, type Run, type ManualRun, type ChatReference } from "./runs.ts";
import { queueLiveMessage, appendLiveEvents } from "./live-turn.ts";
import { loadExecutionDetails, restoreChatExecutions } from "./executions.ts";
import { chatPages } from "./pages.ts";
import { setupWorkspacePicker } from "./workspace-picker.ts";
import { t, modelLabel } from "./locale.ts";
import { liveBootstrap, liveProblem, modelAvailabilityLabel, selectedLiveModel, canLaunchLive } from "./souz-client.ts";
import { renderHistory, historyView, historyStatus } from "./history.ts";
import { fitReply, replyInput, replySubmit, stopButton, setComposerMode, renderMessages } from "./composer.ts";
import { renderRunInspector, metrics, inspectedRun, detailButton } from "./inspector.ts";

const chatModel = element<HTMLButtonElement>("#chat-model");
const chatModelValue = element("#chat-model-value");
const chatModelMenu = element("#chat-model-options");
const newChatButton = element<HTMLButtonElement>("#new-chat");
const chatStatus = element("#chat-status");
const restored = storage.restoreManual(reloading);
export let manualChat = restored?.run;
let manualDraft = restored?.draft ?? "";
let requestedChatModel = restored?.requestedModel ?? "";
let openingArchivedChat:AbortController|undefined;
let loadingDetails:AbortController|undefined;
let draftTimer:number|undefined;
export const chatModelPicker = setupWorkspacePicker(chatModel, {
  choose(option) {
    requestedChatModel = option.dataset.model!;
    saveManualChat();
    renderManualChat();
  },
});


if (manualChat && manualChat.started > (Number(preference("localStorage", storage.historyClearedKey)) || 0))
  storage.saveChatReference(manualChat);
if (manualChat) storage.saveInspection(manualChat);

function saveDraft() {
  clearTimeout(draftTimer);
  storage.saveDraft(manualDraft);
}

export function setDraft(text:string) {
  manualDraft = text;
  updateNewChatButton();
  clearTimeout(draftTimer);
  draftTimer = setTimeout(saveDraft, 200);
}
window.addEventListener("pagehide", saveDraft);

export function saveManualChat() {
  saveDraft();
  storage.saveManual(manualChat, requestedChatModel);
}
export function saveChatInspection(run:ManualRun) {
  if (storage.saveInspection(run) && !historyView.hidden) renderHistory();
}

function showChatHistoryStatus(message = "") {
  historyStatus.textContent = t(message);
  historyStatus.hidden = !message;
}

export function cancelArchivedChatLoad() {
  openingArchivedChat?.abort();
  openingArchivedChat = undefined;
  showChatHistoryStatus();
}

detailButton.onclick = async () => {
  const run = manualChat;
  if (!run?.pendingDetails?.length || loadingDetails) return;
  const controller = new AbortController();
  loadingDetails = controller;
  detailButton.disabled = true;
  try {
    await loadExecutionDetails(api, run, 20, controller.signal);
    if (!controller.signal.aborted && manualChat === run) {
      saveManualChat();
      saveChatInspection(run);
    }
  } finally {
    if (loadingDetails === controller) loadingDetails = undefined;
    if (inspectedRun === run) {
      delete metrics.dataset.version;
      renderRunInspector(run);
    }
  }
};

export async function openArchivedChat(entry:ChatReference, navigateReview:(section:"chat")=>void) {
  if (manualChat?.state === "running") {
    if (manualChat.chatId === entry.id) navigateReview("chat");
    else showChatHistoryStatus("Wait for the current response before opening another chat.");
    return;
  }
  loadingDetails?.abort();
  openingArchivedChat?.abort();
  const controller = new AbortController();
  openingArchivedChat = controller;
  showChatHistoryStatus("Loading chat…");
  try {
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(120_000)]);
    const {stored, events, clientEvents} = await chatPages(api, entry.id, signal);
    if (controller.signal.aborted) return;
    const inspection = storage.readInspection(entry.id);
    const run:ManualRun = {
      manual:true, id:crypto.randomUUID(), chatId:entry.id,
      owner:liveOwner, ownerLabel:liveBootstrap?.user.label, model:entry.model, liveOptions:entry.liveOptions, webSearch:entry.webSearch,
      started:entry.started, elapsed:0, state:"completed", events:[], liveTurns:[],
      latestUserSettings:inspection.latestUserSettings, results:[],
      messages:stored.filter(({role}) => role === "user" || role === "assistant")
        .map(({role, content, createdAt}) => ({
          who:role === "user" ? "You" : "Souz", text:content, at:Math.max(0, Date.parse(createdAt) - entry.started),
        })),
    };
    const latestReply = run.messages.findLast(({who}) => who === "Souz");
    run.results = latestReply ? [{observed:latestReply.text}] : [];
    appendLiveEvents(run, events);
    const savedLiveEvents = inspection.liveEvents ?? [];
    run.events.push(...savedLiveEvents);
    const savedIds = new Set(savedLiveEvents.map(({clientEventId}) => clientEventId));
    appendLiveEvents(run, clientEvents.filter(({clientEventId}) => !savedIds.has(clientEventId)));
    run.events.sort((a, b) => a.at - b.at);
    restoreChatExecutions(run, events, inspection.details);
    await loadExecutionDetails(api, run, 1, signal);
    if (controller.signal.aborted) return;
    if (manualChat?.chatId !== entry.id) manualDraft = "";
    manualChat = run;
    saveManualChat();
    saveChatInspection(run);
    navigateReview("chat");
    replyInput.focus({preventScroll:true});
  } catch {
    if (!controller.signal.aborted) showChatHistoryStatus("Could not load chat.");
  } finally {
    controller.abort();
    if (openingArchivedChat === controller) openingArchivedChat = undefined;
  }
}

export function rememberChatOutcome(run:ManualRun) {
  if (!isTerminal(run) || run.state === "completed") return;
  const outcomes = run.outcomes ??= [];
  const after = run.messages.length;
  if (outcomes.at(-1)?.after !== after)
    outcomes.push({ after, state:run.state, detail:run.liveError });
}

function updateNewChatButton() {
  newChatButton.disabled = manualChat?.state === "running" || (!manualChat && !manualDraft);
}

export function renderManualChat() {
  const run = manualChat;
  const running = run?.state === "running";
  const available = liveBootstrap?.models ?? [];
  const model = run?.model ?? (available.some((entry) => entry.model === requestedChatModel)
    ? requestedChatModel : liveBootstrap ? selectedLiveModel() : "");
  const choices = available.map((entry) => [entry.model, modelLabel(entry.model)]);
  if (!available.some((entry) => entry.model === model))
    choices.unshift([model, model ? modelLabel(model) : modelAvailabilityLabel()]);
  const signature = JSON.stringify(choices);
  if (chatModelMenu.dataset.options !== signature) {
    chatModelPicker.close();
    chatModelMenu.replaceChildren(...choices.map(([id, label], index) => {
      const option = document.createElement("div");
      option.id = "chat-model-option-" + index;
      option.dataset.model = id;
      option.setAttribute("role", "option");
      option.textContent = label;
      return option;
    }));
    chatModelMenu.dataset.options = signature;
  }
  chatModel.value = model;
  for (const option of chatModelMenu.querySelectorAll<HTMLElement>('[role="option"]'))
    option.setAttribute("aria-selected", String(option.dataset.model === model));
  chatModelValue.textContent = chatModelMenu.querySelector('[aria-selected="true"]')?.textContent ?? "";
  chatModel.title = chatModelValue.textContent;
  chatModel.disabled = !!run || !available.length;
  if (chatModel.disabled) chatModelPicker.close();
  updateNewChatButton();
  stopButton.hidden = !running;
  stopButton.disabled = !!run?.stopRequested;
  const status = t(running || isTerminal(run) ? "" : liveProblem);
  if (chatStatus.textContent !== status) chatStatus.textContent = status;

  element("#conversation-heading").textContent = t("Conversation");
  renderMessages(run ?? {messages:[]});
  setComposerMode(true);
  replyInput.inputMode = "text";
  if (replyInput.dataset.run !== (run?.id ?? "new-chat")) {
    replyInput.dataset.run = run?.id ?? "new-chat";
    replyInput.setCustomValidity("");
  }
  if (replyInput.value !== manualDraft) replyInput.value = manualDraft;
  replySubmit.disabled = running || !model || !canLaunchLive() ||
    !available.some((entry) => entry.model === model);
  fitReply();
  renderRunInspector(run);
}

export function sendManualMessage(content:string, recordStep:(run:Run)=>void) {
  const model = chatModel.value;
  if (!liveBootstrap || manualChat?.state === "running" || !canLaunchLive() ||
      !liveBootstrap.models.some((entry) => entry.model === model)) return;
  if (!manualChat) {
    const {locale, timeZone} = liveBootstrap.settings;
    manualChat = {
      manual:true, id:crypto.randomUUID(),
      owner:liveOwner, ownerLabel:liveBootstrap.user.label, model, liveOptions:{locale, timeZone},
      started:Date.now(), elapsed:0, state:"running", messages:[], events:[], results:[], liveTurns:[],
    };
  }
  rememberChatOutcome(manualChat);
  manualDraft = "";
  delete manualChat.stopRequested;
  delete manualChat.liveError;
  manualChat.elapsed = Date.now() - manualChat.started;
  queueLiveMessage(manualChat, content);
  recordStep(manualChat);
}

newChatButton.onclick = () => {
  if (manualChat?.state === "running") return;
  loadingDetails?.abort();
  manualChat = undefined;
  manualDraft = "";
  saveManualChat();
  renderManualChat();
  replyInput.focus();
};
