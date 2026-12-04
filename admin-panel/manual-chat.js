"use strict";

const manualChatStorage = "souz.panel." + liveOwner + ".chat";
const chatModel = document.querySelector("#chat-model");
const newChatButton = document.querySelector("#new-chat");
const stopChatButton = document.querySelector("#stop-chat");
const chatStatus = document.querySelector("#chat-status");
let manualChat;
let manualDraft = "";
let requestedChatModel = "";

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

function renderManualChat() {
  const run = manualChat;
  const running = run?.state === "running";
  const available = liveBootstrap?.models ?? [];
  const model = run?.model ?? (available.some((entry) => entry.model === requestedChatModel)
    ? requestedChatModel : liveBootstrap ? selectedLiveModel() : "");
  const choices = available.map((entry) => new Option(modelLabel(entry.model), entry.model));
  if (!available.some((entry) => entry.model === model))
    choices.unshift(new Option(model ? modelLabel(model) : t(liveProblem || "Loading models…"), model));
  const signature = JSON.stringify(choices.map((option) => [option.value, option.textContent]));
  if (chatModel.dataset.options !== signature) {
    chatModel.replaceChildren(...choices);
    chatModel.dataset.options = signature;
  }
  chatModel.value = model;
  chatModel.disabled = !!run || !available.length;
  newChatButton.disabled = running || (!run && !manualDraft);
  stopChatButton.hidden = !running;
  stopChatButton.disabled = !!run?.stopRequested;
  const status = [
    t(running ? run.stopRequested ? "Stopping…" : "Running" : ({
      cancelled: "Run stopped", failed: "Execution failed",
    })[run?.state] || liveProblem),
    run?.liveError,
  ].filter(Boolean).join(" · ");
  if (chatStatus.textContent !== status) chatStatus.textContent = status;

  document.querySelector("#conversation-heading").textContent = t("Conversation");
  document.querySelector("#part-status").hidden = true;
  deliveryChoice.hidden = true;
  renderMessages(run ?? {messages:[]});
  replyForm.hidden = false;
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
  manualDraft = "";
  delete manualChat.stopRequested;
  delete manualChat.liveError;
  manualChat.elapsed = Date.now() - manualChat.started;
  queueLiveMessage(manualChat, content);
  recordStep(manualChat);
}

chatModel.onchange = () => {
  requestedChatModel = chatModel.value;
  saveManualChat();
};
newChatButton.onclick = () => {
  if (manualChat?.state === "running") return;
  manualChat = undefined;
  manualDraft = "";
  saveManualChat();
  renderManualChat();
  replyInput.focus();
};
stopChatButton.onclick = () => {
  if (manualChat?.state !== "running" || !manualChat.pendingTurn) return;
  manualChat.stopRequested = true;
  recordStep(manualChat);
};
