"use strict";

const manualChatStorage = "souz.panel." + liveOwner + ".chat";
const chatModel = document.querySelector("#chat-model");
const chatModelValue = document.querySelector("#chat-model-value");
const chatModelMenu = document.querySelector("#chat-model-options");
const newChatButton = document.querySelector("#new-chat");
const chatStatus = document.querySelector("#chat-status");
let manualChat;
let manualDraft = "";
let requestedChatModel = "";
let openingArchivedChat;
let draftTimer;
const manualDraftKey = manualChatStorage + ".draft";

const chatModelPicker = setupWorkspacePicker(chatModel, {
  choose(option) {
    requestedChatModel = option.dataset.model;
    saveManualChat();
    renderManualChat();
  },
});


if (performance.getEntriesByType("navigation")[0]?.type === "reload") {
  try {
    const saved = JSON.parse(preference("sessionStorage", manualChatStorage));
    const run = saved?.manual ? saved : saved?.run;
    if (run?.manual === true && run.owner === liveOwner && Array.isArray(run.messages) &&
        Array.isArray(run.events) && Array.isArray(run.liveTurns)) manualChat = run;
    manualDraft = preference("sessionStorage", manualDraftKey) ?? saved?.draft ?? "";
    if (typeof saved?.requestedModel === "string") requestedChatModel = saved.requestedModel;
  } catch { /* Start a fresh chat after an invalid session. */ }
} else {
  remember("sessionStorage", manualChatStorage, "");
  remember("sessionStorage", manualDraftKey, "");
}
if (manualChat?.started > (Number(preference("localStorage", historyClearedKey)) || 0))
  saveChatReference(manualChat);
saveChatInspection(manualChat);

function saveDraft() {
  clearTimeout(draftTimer);
  remember("sessionStorage", manualDraftKey, manualDraft);
}

function scheduleDraftSave() {
  clearTimeout(draftTimer);
  draftTimer = setTimeout(saveDraft, 200);
}
window.addEventListener("pagehide", saveDraft);

function saveManualChat() {
  saveDraft();
  try {
    sessionStorage.setItem(manualChatStorage, JSON.stringify({run:manualChat, requestedModel:requestedChatModel}));
  } catch {
    // A stale pending turn must never be resubmitted after a quota failure.
    try { sessionStorage.removeItem(manualChatStorage); } catch { /* Storage is disabled. */ }
    document.querySelector("#storage-note").hidden = false;
  }
}

function saveChatInspection(run) {
  if (!run?.chatId || !isTerminal(run) || !findArchivedChat(run.chatId)) return;
  const liveEvents = run.events.filter((entry) => entry.clientEventId);
  if (!liveEvents.length && !run.latestUserSettings) return;
  try {
    localStorage.setItem(chatInspectionPrefix + run.chatId, JSON.stringify({
      liveEvents, latestUserSettings:run.latestUserSettings,
    }));
    if (!historyView.hidden) renderHistory();
  } catch {
    document.querySelector("#storage-note").hidden = false;
  }
}

function readChatInspection(chatId) {
  try {
    return JSON.parse(preference("localStorage", chatInspectionPrefix + chatId)) ?? {};
  } catch { return {}; }
}

function showChatHistoryStatus(message = "") {
  historyStatus.textContent = t(message);
  historyStatus.hidden = !message;
}

function cancelArchivedChatLoad() {
  openingArchivedChat?.abort();
  openingArchivedChat = undefined;
  showChatHistoryStatus();
}

async function loadChatPages(chatId, resource, signal) {
  const limit = 100;
  const items = [];
  let clientEvents;
  let afterSeq;
  for (;;) {
    const query = new URLSearchParams({limit});
    if (afterSeq !== undefined) query.set("afterSeq", afterSeq);
    const page = await liveApi("chats/" + chatId + "/" + resource + "?" + query, "GET", undefined, signal);
    items.push(...page.items);
    clientEvents = page.clientEvents ?? clientEvents;
    if (page.items.length < limit) return {items, clientEvents};
    const next = page.items.at(-1)?.seq;
    if (!Number.isSafeInteger(next) || next <= (afterSeq ?? 0)) throw new Error("invalid_chat_history_cursor");
    afterSeq = next;
  }
}

async function restoreChatExecutions(run, events, signal) {
  const starts = new Map();
  const terminals = new Map();
  for (const event of events) {
    if (!event.executionId) continue;
    if (event.type === "execution.started") {
      const {model, provider} = event.payload;
      starts.set(event.executionId, {model, provider, startedAt:event.createdAt});
    } else if (executionEndEvents.has(event.type)) {
      terminals.set(event.executionId, event);
    }
  }
  const ended = [...terminals.values()];
  const batchSize = 6;
  for (let i = 0; i < ended.length && !signal.aborted; i += batchSize) {
    const batch = ended.slice(i, i + batchSize);
    const details = await Promise.all(batch.map(({executionId}) =>
      liveApi("chats/" + run.chatId + "/executions/" + executionId, "GET", undefined, signal).catch(() => null)));
    for (const [index, {executionId, type, payload, createdAt}] of batch.entries()) {
      saveExecutionDetails(run, {executionId}, details[index] ?? starts.get(executionId),
        {data:payload, createdAt}, terminalExecutionStatus(type));
    }
  }
}

async function openArchivedChat(entry) {
  if (manualChat?.state === "running") {
    if (manualChat.chatId === entry.id) navigateReview("chat");
    else showChatHistoryStatus("Wait for the current response before opening another chat.");
    return;
  }
  openingArchivedChat?.abort();
  const controller = new AbortController();
  openingArchivedChat = controller;
  showChatHistoryStatus("Loading chat…");
  try {
    const [{items:stored}, {items:events = [], clientEvents = []}] = await Promise.all([
      loadChatPages(entry.id, "messages", controller.signal),
      loadChatPages(entry.id, "events", controller.signal).catch(() => ({})),
    ]);
    if (controller.signal.aborted) return;
    const inspection = readChatInspection(entry.id);
    const run = {
      manual:true, id:crypto.randomUUID(), chatId:entry.id,
      owner:liveOwner, ownerLabel:liveBootstrap?.user.label, model:entry.model, liveOptions:entry.liveOptions, webSearch:entry.webSearch,
      started:entry.started, elapsed:0, state:"completed", events:[], liveTurns:[],
      latestUserSettings:inspection.latestUserSettings,
      messages:stored.filter(({role}) => role === "user" || role === "assistant")
        .map(({role, content, createdAt}) => ({
          who:role === "user" ? "You" : "Souz", text:content, at:Math.max(0, Date.parse(createdAt) - entry.started),
        })),
    };
    const latestReply = run.messages.findLast(({who}) => who === "Souz");
    run.results = latestReply ? [{observed:latestReply.text}] : [];
    appendLiveEvents(run, events);
    const savedLiveEvents = Array.isArray(inspection.liveEvents) ? inspection.liveEvents : [];
    run.events.push(...savedLiveEvents);
    const savedIds = new Set(savedLiveEvents.map(({clientEventId}) => clientEventId));
    appendLiveEvents(run, clientEvents.filter(({clientEventId}) => !savedIds.has(clientEventId)));
    run.events.sort((a, b) => a.at - b.at);
    await restoreChatExecutions(run, events, controller.signal);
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

function rememberChatOutcome(run) {
  if (!isTerminal(run) || run.state === "completed") return;
  const outcomes = run.outcomes ??= [];
  const after = run.messages.length;
  if (outcomes.at(-1)?.after !== after)
    outcomes.push({ after, state:run.state, detail:run.liveError });
}

function updateNewChatButton() {
  newChatButton.disabled = manualChat?.state === "running" || (!manualChat && !manualDraft);
}

function renderManualChat() {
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
  for (const option of chatModelMenu.children)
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

  document.querySelector("#conversation-heading").textContent = t("Conversation");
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

function sendManualMessage(content) {
  const model = chatModel.value;
  if (manualChat?.state === "running" || !canLaunchLive() ||
      !liveBootstrap.models.some((entry) => entry.model === model)) return;
  if (!manualChat) {
    const {locale, timeZone} = liveBootstrap.settings;
    manualChat = {
      manual:true, id:crypto.randomUUID(),
      owner:liveOwner, ownerLabel:liveBootstrap.user.label, model, liveOptions:{locale, timeZone},
      started:Date.now(), elapsed:0, messages:[], events:[], results:[], liveTurns:[],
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
  manualChat = undefined;
  manualDraft = "";
  saveManualChat();
  renderManualChat();
  replyInput.focus();
};
