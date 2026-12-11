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

const chatModelPicker = setupWorkspacePicker(chatModel, {
  choose(option) {
    requestedChatModel = option.dataset.model;
    saveManualChat();
    renderManualChat();
  },
});

document.querySelector("#open-chat").hidden = false;

if (performance.getEntriesByType("navigation")[0]?.type === "reload") {
  try {
    const saved = JSON.parse(preference("sessionStorage", manualChatStorage));
    const run = saved?.manual ? saved : saved?.run;
    if (run?.manual === true && run.owner === liveOwner && Array.isArray(run.messages) &&
        Array.isArray(run.events) && Array.isArray(run.liveTurns)) manualChat = run;
    if (typeof saved?.draft === "string") manualDraft = saved.draft;
    if (typeof saved?.requestedModel === "string") requestedChatModel = saved.requestedModel;
  } catch { /* Start a fresh chat after an invalid session. */ }
} else {
  remember("sessionStorage", manualChatStorage, "");
}

function saveManualChat() {
  remember("sessionStorage", manualChatStorage, JSON.stringify({
    run:manualChat, draft:manualDraft, requestedModel:requestedChatModel,
  }));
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
    choices.unshift([model, model ? modelLabel(model) : t(liveProblem || "Loading models…")]);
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
  document.querySelector("#part-status").hidden = true;
  deliveryChoice.hidden = true;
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
      manual:true, live:true, id:crypto.randomUUID(), transport:"websocket",
      owner:liveOwner, ownerLabel:liveBootstrap.user.label, model, liveOptions:{locale, timeZone},
      started:Date.now(), elapsed:0, messages:[], events:[], calls:[], results:[], liveTurns:[],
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
