"use strict";

// Shared review links provide the initial language for a new profile.
const reviewLanguage = new URLSearchParams(location.search).get("lang");
language = settings.language || (["en", "ru"].includes(reviewLanguage) ? reviewLanguage : language);
applyLanguage();

const trigger = document.querySelector("#scenario-trigger");
const scenarioValue = document.querySelector("#scenario-value");
const list = document.querySelector("#scenario-options");
const options = [...list.querySelectorAll('[role="option"]')];
const peek = document.querySelector("#scenario-peek");
let selected = list.querySelector('[aria-selected="true"]');
let active = selected;
let anchor = null;
let closeTimer;

function positionPeek() {
  if (!anchor) return;
  const row = anchor.getBoundingClientRect();
  const box = list.hidden ? row : list.getBoundingClientRect();
  const gap = 5;
  const margin = 8;
  const right = box.right + gap;
  const beside = innerWidth - right - margin >= 230;
  const width = Math.min(
    322,
    beside ? innerWidth - right - margin : innerWidth - 2 * margin,
  );
  const x = beside
    ? right
    : Math.max(margin, Math.min(box.left, innerWidth - margin - width));
  let y = row.top;
  let maxHeight = innerHeight - 2 * margin;
  let placeAbove = false;
  if (!beside) {
    const triggerBox = trigger.getBoundingClientRect();
    const top = Math.min(triggerBox.top, box.top);
    const bottom = Math.max(triggerBox.bottom, box.bottom);
    const below = innerHeight - bottom - gap - margin;
    const above = top - margin - gap;
    placeAbove = above > below;
    maxHeight = Math.max(0, placeAbove ? above : below);
    y = placeAbove ? top - gap : bottom + gap;
  }
  peek.style.width = width + "px";
  peek.style.maxHeight = maxHeight + "px";
  peek.style.left = x + "px";
  if (placeAbove) y -= peek.offsetHeight;
  peek.style.top =
    Math.max(margin, Math.min(y, innerHeight - margin - peek.offsetHeight)) +
    "px";
}
function hidePeek() {
  clearTimeout(closeTimer);
  anchor?.removeAttribute("aria-describedby");
  anchor = null;
  peek.hidden = true;
}
function leavePeek() {
  clearTimeout(closeTimer);
  closeTimer = setTimeout(hidePeek, 180);
}
function preview(option, from) {
  if (list.hidden || from === trigger) return;
  clearTimeout(closeTimer);
  anchor?.removeAttribute("aria-describedby");
  anchor = from;
  peek.querySelector("strong").textContent = option.textContent;
  const personal = scenarios[option.dataset.scenario].base;
  const customBrief = document.querySelector("#personal-brief");
  customBrief.hidden = !personal;
  if (personal) customBrief.textContent = scenarios[option.dataset.scenario].prompt;
  for (const brief of peek.querySelectorAll("[data-brief]")) {
    brief.hidden = brief.dataset.brief !== option.dataset.scenario;
  }
  peek.hidden = false;
  anchor.setAttribute("aria-describedby", peek.id);
  positionPeek();
}
function highlight(option, show = true, reveal = false) {
  active.classList.remove("active");
  active = option;
  active.classList.add("active");
  trigger.setAttribute("aria-activedescendant", active.id);
  if (reveal) {
    const row = active.getBoundingClientRect();
    const viewport = list.getBoundingClientRect();
    if (row.top < viewport.top) list.scrollTop -= viewport.top - row.top + 3;
    else if (row.bottom > viewport.bottom) list.scrollTop += row.bottom - viewport.bottom + 3;
  }
  if (show) preview(active, active);
}
function positionScenarioList() {
  if (list.hidden) return;
  const {top, bottom} = list.parentElement.getBoundingClientRect();
  const availableBelow = innerHeight - bottom - 12;
  const availableAbove = top - 12;
  const above = availableBelow < 135 && availableAbove > availableBelow;
  list.classList.toggle("opens-above", above);
  list.style.setProperty("--scenario-list-space", Math.max(0, above ? availableAbove : availableBelow) + "px");
  positionPeek();
}
function openList(keyboard = false) {
  list.hidden = false;
  trigger.setAttribute("aria-expanded", "true");
  positionScenarioList();
  highlight(selected.hidden ? options.find((o) => !o.hidden) : selected, keyboard, true);
}
function closeList() {
  list.hidden = true;
  trigger.setAttribute("aria-expanded", "false");
  trigger.removeAttribute("aria-activedescendant");
  hidePeek();
}
function selectOption(option, record = null) {
  openedRecord = record;
  selected.setAttribute("aria-selected", "false");
  selected = option;
  const compound = selected.dataset.scenario === "sequence";
  document.querySelector("#simple-controls").hidden = compound;
  document.querySelector("#sequence-editor").hidden = !compound;
  document.querySelector("#simple-mode").setAttribute("aria-pressed", String(!compound));
  document.querySelector("#compound-mode").setAttribute("aria-pressed", String(compound));
  if (!compound) lastSimple = selected;
  selected.setAttribute("aria-selected", "true");
  scenarioValue.textContent = selected.textContent;
  closeList();
  renderLaunch();
  if (reviewRuns.size) rememberActive(reviewRuns, selected.dataset.scenario);
}

function chooseScenario(option) {
  const previous = reviewRuns.get(option.dataset.scenario);
  if (isTerminal(previous)) reviewRuns.delete(previous.key);
  selectOption(option);
}
trigger.onclick = () => (list.hidden ? openList() : closeList());
peek.onpointerenter = () => clearTimeout(closeTimer);
peek.onpointerleave = leavePeek;
function bindOption(option) {
  option.onpointerenter = (e) => {
    if (e.pointerType !== "touch") highlight(option);
  };
  option.onpointerleave = leavePeek;
  // Keep keyboard focus on the combobox during pointer selection.
  option.onmousedown = (e) => e.preventDefault();
  option.onclick = () => chooseScenario(option);
}
options.forEach(bindOption);
trigger.onkeydown = (e) => {
  if (e.key === "Tab") {
    closeList();
    return;
  }
  if (["Enter", " "].includes(e.key)) {
    e.preventDefault();
    if (list.hidden) openList(true);
    else chooseScenario(active);
    return;
  }
  if (!["ArrowDown", "ArrowUp", "Home", "End"].includes(e.key)) return;
  e.preventDefault();
  if (list.hidden) {
    openList(true);
    return;
  }
  const visible = options.filter((o) => !o.hidden);
  const index = visible.indexOf(active);
  const next =
    e.key === "Home"
      ? 0
      : e.key === "End"
        ? visible.length - 1
        : Math.max(
            0,
            Math.min(
              visible.length - 1,
              index + (e.key === "ArrowDown" ? 1 : -1),
            ),
          );
  highlight(visible[next], true, true);
};
document.addEventListener("keydown", (e) => {
  if (e.key === "Escape" && (!list.hidden || !peek.hidden)) {
    e.preventDefault();
    closeList();
  }
});
function closeOutside(e) {
  if (!e.target.closest(".scenario-picker, #scenario-peek")) closeList();
}
document.addEventListener("pointerdown", closeOutside);
document.addEventListener("focusin", closeOutside);
window.addEventListener("blur", closeList);
window.addEventListener("resize", positionScenarioList);
document.addEventListener("scroll", positionScenarioList, {
  capture: true,
  passive: true,
});

const launchButton = document.querySelector("#launch-run");
const archiveCaption = document.querySelector("#archive-caption");
const prerequisiteNotice = document.querySelector("#scenario-prerequisites");
let previewParts = null;
const launchStatus = document.querySelector("#launch-status");
const reviewRuns = new Map();
const timers = new Map();
let openedRecord = null;
const stopButton = document.querySelector("#stop-run");
const repeatButton = document.querySelector("#repeat-run");
const returnButton = document.querySelector("#return-current");
const autoReplies = document.querySelector("#auto-replies");
const messages = document.querySelector("#run-messages");
const thinkingBubble = document.querySelector("#thinking-bubble").content.firstElementChild.cloneNode(true);
const thinkingDots = thinkingBubble.querySelector(".thinking-dots");
const outcomeTemplate = document.querySelector("#conversation-outcome");
const outcomeLabels = { completed:"Run completed", cancelled:"Run stopped", failed:"Execution failed" };
let renderedMessageCount = 0;
let renderedOutcomeCount = 0;
const replyForm = document.querySelector("#run-reply");
const replyInput = document.querySelector("#reply-text");
const replySubmit = replyForm.querySelector('[type="submit"]');
const suggestReply = document.querySelector("#suggest-reply");
const deliveryChoice = document.querySelector("#delivery-choice");
const metrics = document.querySelector("#review-metrics");
let preferAutoReplies = false;
autoReplies.onclick = () => {
  preferAutoReplies = !preferAutoReplies;
  autoReplies.setAttribute("aria-pressed", String(preferAutoReplies));
};

function renderMessages(run) {
  const viewport = document.querySelector("#chat-scroll");
  const follow = messages.dataset.run !== run.id || viewport.scrollHeight - viewport.scrollTop - viewport.clientHeight < 32;
  if (!run.id || messages.dataset.run !== run.id) {
    messages.replaceChildren();
    renderedMessageCount = 0;
    renderedOutcomeCount = 0;
    if (run.id) messages.dataset.run = run.id;
    else delete messages.dataset.run;
  }
  const thinking = run.state === "running" && !run.stopRequested;
  if (!thinking) thinkingBubble.remove();
  const indicator = thinkingBubble.parentElement === messages ? thinkingBubble : null;
  const outcomes = run.outcomes ?? (isTerminal(run) ? [
    { after:run.messages.length, state:run.state, detail:run.liveError },
  ] : []);
  const visibleOutcomes = run.manual ? outcomes.filter(({state}) => state !== "completed") : outcomes;
  function appendOutcomes() {
    while (visibleOutcomes[renderedOutcomeCount]?.after === renderedMessageCount)
      messages.insertBefore(renderConversationOutcome(visibleOutcomes[renderedOutcomeCount++]), indicator);
  }
  for (const m of run.messages.slice(renderedMessageCount)) {
    appendOutcomes();
    const row = document.createElement("li");
    const who = document.createElement("strong");
    const fromUser = m.who === "You";
    const body = document.createElement(fromUser ? "p" : "div");
    row.className = fromUser ? "from-user" : "from-agent";
    who.className = "message-author";
    who.textContent = m.who === "Souz" ? "Союз" : t(m.who);
    if (m.intermediate) who.textContent += " · " + t("Intermediate message");
    if (fromUser) body.textContent = m.text;
    else {
      body.className = "message-markdown";
      body.append(renderAssistantMarkdown(m.text.trim()));
    }
    body.lang = run.dialogueLocale;
    if (m.partNumber && run.parts?.length > 1) {
      const step = document.createElement("small");
      step.className = "chat-part";
      step.textContent = t("Step") + " " + m.partNumber + " · " + partName(run.parts[m.partNumber - 1]);
      row.append(step);
    }
    row.append(who, body);
    messages.insertBefore(row, indicator);
    renderedMessageCount++;
  }
  appendOutcomes();
  if (thinking) {
    const label = t("Preparing a reply");
    if (thinkingDots.getAttribute("aria-label") !== label) thinkingDots.setAttribute("aria-label", label);
    if (!indicator) messages.append(thinkingBubble);
  }
  if (!run.id) viewport.scrollTop = 0;
  else if (follow) viewport.scrollTop = viewport.scrollHeight;
}

function renderConversationOutcome(outcome) {
  const row = outcomeTemplate.content.firstElementChild.cloneNode(true);
  row.dataset.state = outcome.state;
  row.querySelector(".outcome-label").textContent = t(outcomeLabels[outcome.state]);
  const detail = row.querySelector(".outcome-detail");
  if (outcome.state === "failed" && outcome.detail) {
    detail.textContent = t(outcome.detail);
    detail.hidden = false;
  }
  return row;
}

function renderConversation(run) {
  document.querySelector("#conversation-heading").textContent = t(run ? "Conversation" : "Conversation before launch");
  previewParts = run ? null : buildParts(selected.dataset.scenario, Date.now());
  renderMessages(run || {
    messages: partOpening(previewParts[0], 1),
    parts: previewParts,
    dialogueLocale: "ru",
  });
  const active = !!run && !isTerminal(run);
  const canReply = run?.state === "waiting" && !hasScriptedReply(run);
  setComposerMode(false, { showReply:active, canReply });
  deliveryChoice.hidden = run?.state !== "delivery" || hasScriptedReply(run);
  if (!run) {
    document.querySelector("#part-status").hidden = true;
    return;
  }
  if (active) {
    if (replyInput.dataset.run !== run.id) {
      replyInput.setCustomValidity("");
      replyInput.dataset.run = run.id;
    }
    replyInput.inputMode = (currentPart(run)?.base ?? fixtureBase(run.key)) === "doctor" ? "numeric" : "text";
    suggestReply.disabled = !canReply || !proposedTurn(run);
    if (replyInput.value !== (run.draft || ""))
      replyInput.value = run.draft || "";
    fitReply();
  }
  const progress = document.querySelector("#part-status");
  progress.hidden = !(run.parts?.length > 1);
  if (!progress.hidden) progress.textContent = (run.partIndex + 1) + " / " + run.parts.length + " · " + partName(currentPart(run));
}

function setComposerMode(manual, { showReply = true, canReply = true } = {}) {
  replyForm.dataset.mode = manual ? "chat" : "scenario";
  launchStatus.hidden = manual;
  document.querySelector("#chat-status").hidden = !manual;
  if (manual) archiveCaption.hidden = prerequisiteNotice.hidden = true;
  replyInput.hidden = replySubmit.hidden = !showReply;
  replyInput.disabled = replySubmit.disabled = !canReply;
  replyInput.maxLength = liveOwner ? 3000 : 120;
  replyInput.placeholder = t(manual ? "Message…" : "Reply…");
  replyInput.setAttribute("aria-label", t(manual ? "Message" : "Reply"));
  const caption = t(manual ? "Send message" : "Send reply");
  replySubmit.title = caption;
  replySubmit.setAttribute("aria-label", caption);
  stopButton.title = t(manual ? "Stop reply" : "Stop run");
  stopButton.setAttribute("aria-label", stopButton.title);
  suggestReply.hidden = manual || !showReply;
}

function renderLaunch() {
  if (reviewSection === "chat") {
    renderManualChat();
    return;
  }
  const key = selected.dataset.scenario;
  const latest = reviewRuns.get(key);
  const busy = !!latest && !isTerminal(latest);
  const unavailable = liveOwner && !canLaunchLive();
  const run = openedRecord || latest;
  const bases = run?.parts?.map((part) => part.base) ?? (key === "sequence" ? sequenceKeys : [key]).map(fixtureBase);
  const enabledTools = liveOwner ? liveBootstrap?.settings.enabledTools : null;
  const missingBudgetTools = bases.includes("budget-report") && enabledTools &&
    ["Calculator", "NewFile", "SearchFileContent"].some((tool) => !enabledTools.includes(tool));
  prerequisiteNotice.hidden = !missingBudgetTools || !!openedRecord;
  if (missingBudgetTools) prerequisiteNotice.textContent = t("The budget report requires Calculator, NewFile and SearchFileContent.");
  document.querySelector("#edit-copy").hidden = !scenarios[key].base || !!openedRecord;
  if (key === "sequence") renderSequence(run, busy);
  const focused = document.activeElement;
  launchButton.disabled = busy || !!openedRecord || unavailable;
  launchButton.hidden = busy || !!openedRecord;
  launchButton.title = t(isTerminal(run) ? "Run again" : liveOwner ? "Run scenario" : "Run demo");
  launchButton.setAttribute("aria-label", launchButton.title);
  stopButton.hidden = !busy || !!openedRecord;
  stopButton.disabled = !!latest?.stopRequested;
  if (focused === launchButton && !stopButton.hidden) stopButton.focus();
  if (focused === stopButton && stopButton.hidden && !launchButton.disabled) launchButton.focus();
  repeatButton.hidden = !openedRecord || !!openedRecord.preview;
  repeatButton.disabled = busy || unavailable;
  returnButton.hidden = !openedRecord;
  archiveCaption.hidden = !openedRecord;
  if (openedRecord) archiveCaption.textContent = t(run.preview ? "Preview run" : "Saved run") + " · " + runName(run) + " · " + runStamp(run);
  autoReplies.hidden = !!openedRecord;
  autoReplies.disabled = busy;
  autoReplies.setAttribute("aria-pressed", String(busy ? latest.autoReply : preferAutoReplies));
  renderConversation(run);
  renderRunInspector(run);
  launchStatus.dataset.state = run?.state || "idle";
  const waitingLabel = run && hasScriptedReply(run) ? "Replaying scripted reply" : "";
  const statusLabels = {
    running: run?.stopRequested ? "Stopping…" : "",
    waiting: waitingLabel,
    delivery: waitingLabel,
    completed: "",
    cancelled: "",
    failed: "",
  };
  const status = t(statusLabels[run?.state] ?? (liveOwner ? liveProblem : ""));
  if (launchStatus.textContent !== status) launchStatus.textContent = status;
}

function renderTrace(run) {
  document.querySelector("#run-event-source").textContent = t(run.live
    ? "Conversation events and requests to client tools. Server tool calls are recorded separately."
    : "Run timeline. Events in this demo are simulated.");
  const container = document.querySelector("#review-events");
  if (container.dataset.run !== run.id || container.dataset.lang !== language) {
    container.replaceChildren();
    container.dataset.run = run.id;
    container.dataset.lang = language;
  }
  for (const entry of run.events.slice(container.childElementCount)) {
    const details = document.createElement("details");
    const summary = document.createElement("summary");
    const time = document.createElement("time");
    time.textContent = duration(entry.at);
    const caption = [t(missingClientContext(entry) ? "Client tool unavailable" : entry.title)];
    if (entry.backendType === "thread.status") caption.push(t(threadStatusLabels[entry.data.status] ?? entry.data.status));
    if (entry.backendType?.startsWith("tool.call.") && entry.data.name) caption.push(entry.data.name);
    if (entry.data.query) caption.push(entry.data.query);
    if (Number.isFinite(entry.data.durationMs)) caption.push(duration(entry.data.durationMs));
    summary.append(caption.join(" · "), time);
    const payload = document.createElement("pre");
    payload.textContent = JSON.stringify(entry.data, null, 2);
    details.append(summary, payload);
    container.append(details);
  }
}

const inspectorTabs = [...document.querySelectorAll("#review-inspector .tabs button")];
let activeInspectorTab = inspectorTabs[0];
let inspectedRun;

for (const tab of inspectorTabs) {
  tab.onclick = () => {
    activeInspectorTab = tab;
    renderRunInspector(inspectedRun);
  };
}

function renderRunInspector(run) {
  inspectedRun = run;
  const reference = document.querySelector("#run-reference");
  reference.hidden = !run;
  if (run) reference.textContent = run.id.slice(0, 8);
  const empty = document.querySelector("#run-details-empty");
  empty.hidden = !!run;
  empty.textContent = t(reviewSection === "chat"
    ? "Send a message to see its execution details here."
    : "Run the scenario to see its details here.");
  for (const tab of inspectorTabs) {
    const active = tab === activeInspectorTab;
    tab.setAttribute("aria-pressed", String(active));
    document.getElementById(tab.getAttribute("aria-controls")).hidden = !run || !active;
  }
  if (!run) {
    renderOutgoing(null);
    return;
  }
  // Keep all tabs current, including the one the user opens after a turn.
  renderRunResult(run);
  renderOutgoing(run);
  renderRunMetrics(run);
  renderTrace(run);
  displayRunSettings(run);
}

setInterval(() => {
  if (["scenarios", "chat"].includes(reviewSection) && inspectedRun && !isTerminal(inspectedRun) && !metrics.hidden)
    renderRunMetrics(inspectedRun);
}, 1000);

function setReviewLanguage(next) {
  language = next;
  applyLanguage();
  renderSectionTitle();
  scenarioValue.textContent = selected.textContent;
  if (anchor) preview(list.hidden ? selected : active, anchor);
  delete messages.dataset.run;
  replyInput.setCustomValidity("");
  renderLaunch();
  if (!historyView.hidden) renderHistory();
  if (!statisticsView.hidden) renderAnalysis();
  if (document.querySelector("#tour").open) reviewGuide.placeTour();
  showSettings();
}

function renderRunMetrics(run) {
  document.querySelector("#review-elapsed").textContent = duration(
    isTerminal(run) ? run.elapsed : Date.now() - run.started,
  );
  const executionTimes = (run.executions ?? []).map(({startedAt, finishedAt}) => Date.parse(finishedAt) - Date.parse(startedAt));
  const hasExecutionTime = executionTimes.length > 0 && executionTimes.every(Number.isFinite);
  document.querySelector("#review-execution-time-row").hidden = !hasExecutionTime;
  if (hasExecutionTime)
    document.querySelector("#review-execution-time").textContent = duration(executionTimes.reduce((sum, time) => sum + time, 0));
  const usageVersion = [run.id, run.state, run.calls.length, run.liveTurns?.length, language].join("/");
  if (metrics.dataset.version === usageVersion) return;
  metrics.dataset.version = usageVersion;
  const callList = document.querySelector("#review-call-list");
  const previous = callList.querySelector(".table-wrap");
  const scrollLeft = metrics.dataset.run === run.id ? previous?.scrollLeft ?? 0 : 0;
  const keepFocus = !!previous && document.activeElement === previous;
  metrics.dataset.run = run.id;
  if (run.live) {
    renderLiveUsage(run);
  } else {
    document.querySelector("#review-tokens").textContent = numberText(
      run.calls.length ? sumKnown(run.calls.flatMap((c) => [c.inputTokens, c.outputTokens])) : 0,
    );
    document.querySelector("#review-cost").textContent = money(
      run.calls.length ? sumKnown(run.calls.map((c) => estimatedCost(c, run.rateCard))) : 0,
    );
    document.querySelector("#review-call-count").textContent = "(" + run.calls.length + ")";
    if (run.calls.length) callList.innerHTML = renderCallTable(run);
    else callList.textContent = t(isTerminal(run)
      ? "Stopped before the first LLM call."
      : "Waiting for the first simulated LLM call.");
  }
  const tableViewport = callList.querySelector(".table-wrap");
  if (tableViewport) {
    tableViewport.tabIndex = 0;
    tableViewport.setAttribute("role", "region");
    tableViewport.setAttribute("aria-label", t(run.live ? "Usage by turn" : "LLM calls"));
    tableViewport.scrollLeft = scrollLeft;
    if (keepFocus) tableViewport.focus({preventScroll:true});
  }
}

function hasScriptedReply(run) {
  if (run.live) return (run.autoReply || !!nextRecordedInput(run)) && !!proposedTurn(run);
  if (run.parts) return (run.autoReply && !run.needsCorrection) || !!nextRecordedInput(run);
  return run.autoReply || (run.state === "waiting" && !!run.replayAnswer) ||
    (run.state === "delivery" && typeof run.replayDelivery === "boolean");
}

function recordStep(run) {
  if (run.manual) {
    rememberChatOutcome(run);
    saveManualChat();
    if (reviewSection === "chat") renderManualChat();
    scheduleStep(run);
    return;
  }
  if (isTerminal(run)) {
    saveArchive(run);
    if (!historyView.hidden) renderHistory();
    if (!statisticsView.hidden) renderAnalysis();
  }
  rememberActive(reviewRuns, selected.dataset.scenario);
  if (selected.dataset.scenario === run.key) renderLaunch();
  scheduleStep(run);
}

function scheduleStep(run) {
  if (isTerminal(run) || (run.state !== "running" && !hasScriptedReply(run))) return;
  if (run.live) {
    if (advancingRuns.has(run.id) || timers.has(run.id)) return;
    timers.set(run.id, setTimeout(() => {
      timers.delete(run.id);
      advanceLive(run);
    }, 400));
    return;
  }
  // Leave each state visible long enough to follow the scripted exchange.
  const delay = Math.max(850, run.next - Date.now());
  const timer = window.setTimeout(() => {
    timers.delete(run.id);
    if (isTerminal(run) || reviewRuns.get(run.key) !== run) return;
    run.elapsed = Date.now() - run.started;
    stepPanel(run);
    recordStep(run);
  }, delay);
  timers.set(run.id, timer);
}

const nativeReplySizing = CSS.supports("field-sizing", "content");
let replyResizeFrame;

function fitReply() {
  cancelAnimationFrame(replyResizeFrame);
  replyResizeFrame = requestAnimationFrame(() => {
    if (!replyInput.getClientRects().length) return;
    const scrollTop = replyInput.scrollTop;
    // Measure with the inline buttons so stacking cannot change its own threshold.
    replyForm.removeAttribute("data-reply-stacked");
    if (!nativeReplySizing) {
      replyInput.style.height = "auto";
      const borders = replyInput.offsetHeight - replyInput.clientHeight;
      replyInput.style.height = replyInput.scrollHeight + borders + "px";
      // Some textarea layouts only count a trailing blank line after the resize.
      if (replyInput.scrollHeight > replyInput.clientHeight)
        replyInput.style.height = replyInput.scrollHeight + borders + "px";
    }
    if (replyForm.dataset.mode === "chat") {
      const {lineHeight, paddingTop, paddingBottom} = getComputedStyle(replyInput);
      const textHeight = replyInput.scrollHeight - parseFloat(paddingTop) - parseFloat(paddingBottom);
      const lines = Math.round(textHeight / parseFloat(lineHeight));
      replyForm.toggleAttribute("data-reply-stacked", lines >= 3);
    }
    replyInput.scrollTop = scrollTop;
  });
}

let replyFormWidth;
new ResizeObserver(([entry]) => {
  const width = entry.contentRect.width;
  if (width === replyFormWidth) return;
  replyFormWidth = width;
  fitReply();
}).observe(replyForm);
replyInput.oninput = () => {
  fitReply();
  replyInput.setCustomValidity("");
  if (reviewSection === "chat") {
    manualDraft = replyInput.value;
    updateNewChatButton();
    saveManualChat();
    return;
  }
  const run = reviewRuns.get(selected.dataset.scenario);
  if (!openedRecord && run?.state === "waiting") {
    run.draft = replyInput.value;
    rememberActive(reviewRuns, selected.dataset.scenario);
  }
};

replyInput.onkeydown = (e) => {
  if (e.key === "Enter" && !e.shiftKey && !e.isComposing) {
    e.preventDefault();
    if (!e.repeat && !replySubmit.disabled) replyForm.requestSubmit();
  }
};

replyForm.onsubmit = (e) => {
  e.preventDefault();
  if (replySubmit.disabled) return;
  if (reviewSection === "chat") {
    const text = replyInput.value.trim();
    if (text) sendManualMessage(text);
    return;
  }
  const run = reviewRuns.get(selected.dataset.scenario);
  if (openedRecord || !run || run.state !== "waiting" || hasScriptedReply(run)) return;
  const value = replyInput.value.trim();
  if (!value) {
    replyInput.setCustomValidity(t("Enter a reply."));
    replyInput.reportValidity();
    return;
  }
  if (replyInput.inputMode === "numeric" &&
      (!Number.isInteger(Number(value)) || Number(value) < 1 || Number(value) > 1000000)) {
    replyInput.setCustomValidity(t("Enter a budget from 1 to 1,000,000 RUB."));
    replyInput.reportValidity();
    return;
  }
  run.elapsed = Date.now() - run.started;
  if (run.live) replyLive(run, value);
  else if (run.parts) flowReply(run, value);
  else answer(run, value);
  delete run.draft;
  recordStep(run);
};

deliveryChoice.onclick = (e) => {
  const button = e.target.closest("button");
  const run = reviewRuns.get(selected.dataset.scenario);
  if (!button || openedRecord || !run || run.state !== "delivery" || hasScriptedReply(run)) return;
  run.elapsed = Date.now() - run.started;
  if (run.parts) flowReply(run, "", button.id !== "allow-delivery");
  else if (button.id === "allow-delivery") answer(run, "");
  else declineDelivery(run);
  recordStep(run);
};

function launchRun(source = null) {
  if (source?.preview || (liveOwner && !canLaunchLive())) return;
  const key = selected.dataset.scenario;
  const prior = reviewRuns.get(key);
  if (prior && !isTerminal(prior)) return;
  const run = createFixtureRun(key, {
    id: crypto.randomUUID(),
    scenarioCopy: source ? source.scenarioCopy : snapshotCopy(key),
    model: source?.model ?? settings.model,
    environment: source
      ? { ...(source.environment ?? defaultEnvironment) }
      : { bundle: settings.bundle, mcp: settings.mcp, destination: deliveryDestination() },
    outcome: source?.outcome ?? "pass",
    inputText: source?.inputText ?? previewParts?.[0].turns[0] ?? scenarios[key].prompt,
    autoReply: source?.autoReply ?? preferAutoReplies,
    scriptedReply: source?.scriptedReply ?? scenarios[key].initial,
  });
  if (source) {
    run.repeatOf = source.id;
    run.replayAnswer = source.answer || source.replayAnswer;
    const choice = source.events.find((e) => ["Delivery requested", "Delivery declined"].includes(e.title));
    run.replayDelivery = choice?.data.confirmed ?? source.replayDelivery;
  }
  openedRecord = null;
  if (liveOwner) prepareLiveRun(run, source, previewParts);
  else {
    prepareFlow(run, source, previewParts);
    initializeCalls(run);
  }
  reviewRuns.set(key, run);
  if (!liveOwner) startPanelRun(run);
  if (!source && previewParts) messages.dataset.run = run.id;
  recordStep(run);
}

launchButton.onclick = () => launchRun();
repeatButton.onclick = () => { if (openedRecord) launchRun(openedRecord); };
stopButton.onclick = () => {
  const manual = reviewSection === "chat";
  const run = manual ? manualChat : reviewRuns.get(selected.dataset.scenario);
  if (!run || isTerminal(run) || run.stopRequested || (manual ? !run.pendingTurn : openedRecord)) return;
  if (run.live && run.pendingTurn) {
    run.stopRequested = true;
    recordStep(run);
    return;
  }
  clearTimeout(timers.get(run.id));
  timers.delete(run.id);
  run.elapsed = Date.now() - run.started;
  run.state = "cancelled";
  delete run.draft;
  event(run, "Run stopped", { status: "cancelled" });
  recordStep(run);
};
function openArchivedRun(run) {
  navigateReview("scenarios");
  selectOption(options.find((o) => o.dataset.scenario === run.key), run);
  (repeatButton.hidden || repeatButton.disabled ? returnButton : repeatButton).focus();
}
document.querySelector("#history-items").onclick = (e) => {
  const run = findArchivedRun(e.target.closest("button")?.dataset.id);
  if (!run) return;
  openArchivedRun(run);
};
returnButton.onclick = () => {
  selectOption(selected);
  (stopButton.hidden ? launchButton : stopButton).focus();
};

const sectionLinks = [...document.querySelectorAll(".activity-rail [data-section]")];
const sectionTitle = document.querySelector("#section-title");
const sectionDrawer = document.querySelector("#section-drawer");
const drawerBackdrop = document.querySelector("#drawer-backdrop");
const reviewMain = document.querySelector(".review-main");
const compactDrawer = matchMedia("(max-width: 720px)");
const sections = {
  scenarios: {title: "Scenarios", view: document.querySelector("#view-scenarios"), render: renderLaunch},
  statistics: {title: "Statistics", view: statisticsView, render: renderAnalysis},
  history: {title: "History", view: historyView, render: renderHistory},
  settings: {title: "Settings", view: settingsView, render: showSettings},
};
const conversationLayout = document.querySelector("#conversation-layout");
if (liveOwner) sections.chat = {title:"Chat", view:document.querySelector("#view-chat"), render:renderManualChat};
let reviewSection;

function renderSectionTitle() {
  const title = t(sections[reviewSection].title);
  sectionTitle.textContent = title;
  document.title = title + " · " + t("Souz");
}

function setSectionDrawer(open) {
  let visible = false;
  for (const link of sectionLinks) {
    const menuId = link.getAttribute("aria-controls");
    if (!menuId) continue;
    const expanded = open && link.dataset.section === reviewSection;
    document.getElementById(menuId).hidden = !expanded;
    link.setAttribute("aria-expanded", String(expanded));
    visible ||= expanded;
  }
  sectionDrawer.hidden = !visible;
  drawerBackdrop.hidden = !visible || !compactDrawer.matches;
  if (!drawerBackdrop.hidden && reviewMain.contains(document.activeElement))
    sectionLinks.find((link) => link.dataset.section === reviewSection)?.focus({ preventScroll:true });
  reviewMain.inert = !drawerBackdrop.hidden;
}

function dismissSectionDrawer() {
  setSectionDrawer(false);
  sectionLinks.find((link) => link.dataset.section === reviewSection)?.focus({ preventScroll:true });
}

drawerBackdrop.onclick = dismissSectionDrawer;
compactDrawer.addEventListener("change", () => setSectionDrawer(!sectionDrawer.hidden));
sectionDrawer.addEventListener("click", (event) => {
  if (compactDrawer.matches && !sectionDrawer.hidden && event.target.closest("#scenario-menu button, #settings-menu button"))
    dismissSectionDrawer();
});
sectionDrawer.addEventListener("change", (event) => {
  if (compactDrawer.matches && !sectionDrawer.hidden && event.target.id === "chat-model")
    dismissSectionDrawer();
});
document.addEventListener("keydown", (event) => {
  if (event.key !== "Escape" || event.defaultPrevented || sectionDrawer.hidden || document.querySelector("dialog[open]")) return;
  if (!compactDrawer.matches && !sectionDrawer.contains(document.activeElement) &&
      !sectionLinks.includes(document.activeElement)) return;
  event.preventDefault();
  dismissSectionDrawer();
});

function showReviewSection(section, openDrawer = !compactDrawer.matches) {
  if (reviewSection === section) return;
  if (reviewSection === "settings") bundleError.hidden = true;
  reviewSection = section;
  if (section === "chat") sections.chat.view.append(conversationLayout);
  else if (conversationLayout.parentElement !== sections.scenarios.view) peek.before(conversationLayout);
  for (const [key, info] of Object.entries(sections)) info.view.hidden = key !== section;
  for (const link of sectionLinks) {
    if (link.dataset.section === section) link.setAttribute("aria-current", "page");
    else link.removeAttribute("aria-current");
  }
  setSectionDrawer(openDrawer);
  closeList();
  renderSectionTitle();
  sections[section].render();
  window.scrollTo(0, 0);
}

function navigateReview(section, openDrawer) {
  if (reviewSection === section) return;
  history.pushState(null, "", "#" + section);
  showReviewSection(section, openDrawer);
}

function restoreReviewSection() {
  const key = location.hash.slice(1);
  showReviewSection(Object.hasOwn(sections, key) ? key : liveOwner ? "chat" : "scenarios");
}

for (const link of sectionLinks) {
  link.addEventListener("click", (e) => {
    if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) return;
    e.preventDefault();
    const section = link.dataset.section;
    const menuId = link.getAttribute("aria-controls");
    const switching = reviewSection !== section;
    if (switching) navigateReview(section, true);
    else if (menuId) setSectionDrawer(sectionDrawer.hidden);
    if (e.detail !== 0) return;
    if (menuId && !sectionDrawer.hidden)
      document.getElementById(menuId).querySelector("button:not(:disabled, [hidden]), select:not(:disabled)")?.focus();
    else if (switching && !menuId) sectionTitle.focus();
  });
}
window.addEventListener("hashchange", restoreReviewSection);

let lastSimple = selected;
suggestReply.onclick = () => {
  const run = reviewRuns.get(selected.dataset.scenario);
  if (openedRecord || run?.state !== "waiting") return;
  replyInput.value = proposedTurn(run) || "";
  replyInput.dispatchEvent(new Event("input"));
  replyInput.focus();
};
function openPanelDialog(dialog, opener) {
  opener.focus();
  dialog.showModal();
}
function showDemoEntry() {
  const entryKey = "souz.panel.demoEntered";
  if (!liveOwner || preference("localStorage", entryKey)) return;
  const dialog = document.querySelector("#demo-entry");
  const entry = document.querySelector("#enter-demo");
  const status = document.querySelector("#demo-entry-status");
  const logo = dialog.querySelector(".demo-entry-logo");
  const languages = [...dialog.querySelectorAll("[data-lang]")];
  const themeOptions = [...dialog.querySelectorAll("[data-theme-option]")];
  const controls = [...languages, ...themeOptions, entry];
  let chosenLanguage = "ru";
  setReviewLanguage(chosenLanguage);
  dialog.addEventListener("cancel", (event) => event.preventDefault());
  for (const button of languages) {
    button.onclick = () => {
      chosenLanguage = button.dataset.lang;
      setReviewLanguage(chosenLanguage);
      status.textContent = "";
    };
  }
  for (const button of themeOptions) {
    button.onclick = () => {
      if (document.documentElement.dataset.theme === button.dataset.themeOption) return;
      applyTheme(button.dataset.themeOption);
      for (const animation of logo.getAnimations({subtree:true})) {
        animation.currentTime = 0;
        animation.play();
      }
    };
  }
  entry.onclick = async () => {
    for (const button of controls) button.disabled = true;
    status.textContent = t("Saving language…");
    try {
      const {settings: saved} = await liveApi("settings", "PATCH", {interfaceLanguage:chosenLanguage});
      saveSetting("language", saved.interfaceLanguage);
    } catch {
      status.textContent = t("Could not save the language. Try again.");
      for (const button of controls) button.disabled = false;
      entry.focus();
      return;
    }
    savePanelTheme();
    remember("localStorage", entryKey, "true");
    dialog.close();
    sectionTitle.focus({preventScroll:true});
  };
  dialog.showModal();
}
readCopies();
if (liveOwner) {
  document.querySelector("#option-budget-report").hidden = false;
  document.querySelector('#copy-form option[value="budget-report"]').hidden = false;
  if (manualChat) scheduleStep(manualChat);
}
sequenceKeys = sequenceKeys.filter((key) => Object.hasOwn(scenarios, key) && key !== "sequence");
if (sequenceKeys.length < 2) sequenceKeys = ["clinic", "train", "theatre"];
const restored = restoreActive();
for (const run of restored?.activeRuns || []) {
  reviewRuns.set(run.key, run);
  scheduleStep(run);
}
const restoredOption = options.find((o) => o.dataset.scenario === restored?.selectedKey);
if (restoredOption) selectOption(restoredOption);
restoreReviewSection();
showDemoEntry();
