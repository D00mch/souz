import { api, liveOwner, storage, reloading, preference, remember, reviewStoragePrefix, type Section } from "./context.ts";
import { element } from "./dom.ts";
import { proposedTurn, nextRecordedInput, isTerminal, scenarioKey, type ScenarioKey, type ScenarioRun, type Run } from "./runs.ts";
import { advanceLive, advancingRuns, replyLive, queueLiveMessage } from "./live-turn.ts";
import { errorCode } from "../../shared/panel.ts";
import { setupWorkspacePicker, setupSelects, syncWorkspaceSelects } from "./workspace-picker.ts";
import { settingsView, savedInterfaceLanguage, saveInterfaceLanguage } from "./workspace.ts";
import { t, language, applyLanguage } from "./locale.ts";
import { applyTheme, setupTheme } from "./theme.ts";
import { setupGuide } from "./onboarding.ts";
import { liveBootstrap, liveProblem, panelWebSearchEnabled, renderLiveSettingsLabels, selectedLiveModel, canLaunchLive, savePanelTheme, setupSettings, loadSettings } from "./souz-client.ts";
import { reviewName, runName, scenarioTurns } from "./scenarios.ts";
import { renderAnalysis, statisticsView } from "./analysis.ts";
import { renderHistory, historyView, runStamp, setupHistory } from "./history.ts";
import { archiveCaption, messages, fitReply, replyInput, replySubmit, replyForm, stopButton, suggestReply, setComposerMode, renderMessages } from "./composer.ts";
import { renderRunInspector } from "./inspector.ts";
import { manualChat, setDraft, openArchivedChat, cancelArchivedChatLoad, renderManualChat, sendManualMessage, chatModelPicker, saveManualChat, saveChatInspection, rememberChatOutcome } from "./chat.ts";

// Shared review links provide the initial language for a new profile.
const reviewLanguage = new URLSearchParams(location.search).get("lang");
applyLanguage(savedInterfaceLanguage || (reviewLanguage === "en" || reviewLanguage === "ru" ? reviewLanguage : language));

const trigger = element<HTMLButtonElement>("#scenario-trigger");
const scenarioValue = element("#scenario-value");
const list = element("#scenario-options");
const peek = element("#scenario-peek");
let selectedScenario = scenarioKey.options[0];
let anchor:HTMLElement|null = null;
let closeTimer:number|undefined;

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
function preview(option:HTMLElement) {
  clearTimeout(closeTimer);
  anchor?.removeAttribute("aria-describedby");
  anchor = option;
  element("strong", peek).textContent = option.textContent;
  for (const brief of peek.querySelectorAll<HTMLElement>("[data-brief]")) {
    brief.hidden = brief.dataset.brief !== option.dataset.scenario;
  }
  peek.hidden = false;
  anchor.setAttribute("aria-describedby", peek.id);
  positionPeek();
}
function renderScenarioPicker() {
  closeList();
  scenarioValue.textContent = openedRecord ? runName(openedRecord) : reviewName(selectedScenario);
  list.replaceChildren(...scenarioKey.options.map((key) => {
    const option = document.createElement("div");
    option.id = "option-" + key;
    option.dataset.scenario = key;
    option.setAttribute("role", "option");
    option.setAttribute("aria-selected", String(key === selectedScenario));
    option.textContent = reviewName(key);
    return option;
  }));
}

function selectScenario(key:ScenarioKey, record:ScenarioRun|null = null) {
  openedRecord = record;
  selectedScenario = key;
  renderScenarioPicker();
  renderLaunch();
  if (reviewRuns.size) storage.rememberActive(reviewRuns, selectedScenario);
}

function chooseScenario(key:ScenarioKey) {
  const previous = reviewRuns.get(key);
  if (isTerminal(previous)) reviewRuns.delete(previous.key);
  selectScenario(key);
}
const {close:closeList} = setupWorkspacePicker(trigger, {
  choose:(option) => chooseScenario(scenarioKey.parse(option.dataset.scenario)), preview, leave:leavePeek,
  dismiss:hidePeek, reposition:positionPeek, related:peek,
});
peek.onpointerenter = () => clearTimeout(closeTimer);
peek.onpointerleave = leavePeek;

const launchButton = element<HTMLButtonElement>("#launch-run");
let previewTurns:string[]|undefined;
const launchStatus = element("#launch-status");
const reviewRuns = new Map<ScenarioKey,ScenarioRun>();
const timers = new Map<string,number>();
let openedRecord:ScenarioRun|null = null;
const repeatButton = element<HTMLButtonElement>("#repeat-run");
const returnButton = element<HTMLButtonElement>("#return-current");
const autoReplies = element<HTMLButtonElement>("#auto-replies");
let preferAutoReplies = true;
autoReplies.onclick = () => {
  preferAutoReplies = !preferAutoReplies;
  autoReplies.setAttribute("aria-pressed", String(preferAutoReplies));
};

function renderConversation(run?:ScenarioRun) {
  element("#conversation-heading").textContent = t(run ? "Conversation" : "Conversation before launch");
  previewTurns = run ? undefined : scenarioTurns(selectedScenario);
  renderMessages(run || {
    messages: [{who:"You", text:previewTurns![0], at:0}],
    dialogueLocale: "ru",
  });
  const active = !!run && !isTerminal(run);
  const canReply = run?.state === "waiting" && !hasScriptedReply(run);
  setComposerMode(false, { showReply:active, canReply });
  if (active) {
    if (replyInput.dataset.run !== run.id) {
      replyInput.setCustomValidity("");
      replyInput.dataset.run = run.id;
    }
    suggestReply.disabled = !canReply || !proposedTurn(run);
    if (replyInput.value !== (run.draft || ""))
      replyInput.value = run.draft || "";
    fitReply();
  }
}

function renderLaunch() {
  if (reviewSection === "chat") {
    renderManualChat();
    return;
  }
  const key = selectedScenario;
  const latest = reviewRuns.get(key);
  const busy = !!latest && !isTerminal(latest);
  const unavailable = !canLaunchLive();
  const run = openedRecord || latest;
  const focused = document.activeElement;
  launchButton.disabled = busy || !!openedRecord || unavailable;
  launchButton.hidden = busy || !!openedRecord;
  launchButton.title = t(isTerminal(run) ? "Run again" : "Run scenario");
  launchButton.setAttribute("aria-label", launchButton.title);
  stopButton.hidden = !busy || !!openedRecord;
  stopButton.disabled = !!latest?.stopRequested;
  if (focused === launchButton && !stopButton.hidden) stopButton.focus();
  if (focused === stopButton && stopButton.hidden && !launchButton.disabled) launchButton.focus();
  repeatButton.hidden = !openedRecord;
  repeatButton.disabled = busy || unavailable;
  returnButton.hidden = !openedRecord;
  archiveCaption.hidden = !openedRecord;
  if (openedRecord) archiveCaption.textContent = t("Saved run") + " · " + runName(openedRecord) + " · " + runStamp(openedRecord);
  autoReplies.hidden = !!openedRecord;
  autoReplies.disabled = busy;
  autoReplies.setAttribute("aria-pressed", String(busy ? latest.autoReply : preferAutoReplies));
  renderConversation(run);
  renderRunInspector(run);
  const problem = !busy ? liveProblem : "";
  const status = t(problem === "Unavailable" ? "No model is available to run this scenario." : problem);
  launchStatus.hidden = !status;
  if (launchStatus.textContent !== status) launchStatus.textContent = status;
}

function setReviewLanguage(next:string) {
  applyLanguage(next);
  renderSectionTitle();
  renderScenarioPicker();
  delete messages.dataset.run;
  replyInput.setCustomValidity("");
  renderLaunch();
  if (!historyView.hidden) renderHistory();
  if (!statisticsView.hidden) renderAnalysis();
  if (element<HTMLDialogElement>("#tour").open) reviewGuide.placeTour();
  renderLiveSettingsLabels();
  syncWorkspaceSelects();
}

function hasScriptedReply(run:Run) {
  return !run.manual && (run.autoReply || !!nextRecordedInput(run)) && !!proposedTurn(run);
}

function recordStep(run:Run) {
  if (run.manual) {
    rememberChatOutcome(run);
    saveManualChat();
    saveChatInspection(run);
    if (reviewSection === "chat") renderManualChat();
    scheduleStep(run);
    return;
  }
  if (isTerminal(run)) {
    storage.saveArchive(run);
    if (!historyView.hidden) renderHistory();
    if (!statisticsView.hidden) renderAnalysis();
  }
  storage.rememberActive(reviewRuns, selectedScenario);
  if (selectedScenario === run.key) renderLaunch();
  scheduleStep(run);
}

function scheduleStep(run:Run) {
  if (isTerminal(run) || (run.state !== "running" && !hasScriptedReply(run))) return;
  if (advancingRuns.has(run.id) || timers.has(run.id)) return;
  timers.set(run.id, setTimeout(() => {
    timers.delete(run.id);
    void advanceLive(run, {api, recordStep, scheduleStep, panelWebSearchEnabled, runName,
      archiveChat(chat) {
        if (storage.saveChatReference(chat) && !historyView.hidden) renderHistory();
      },
    });
  }, run.pendingTurn?.pollDelay ?? 400));
}

replyInput.oninput = () => {
  fitReply();
  replyInput.setCustomValidity("");
  if (reviewSection === "chat") {
    setDraft(replyInput.value);
    return;
  }
  const run = reviewRuns.get(selectedScenario);
  if (!openedRecord && run?.state === "waiting") {
    run.draft = replyInput.value;
    storage.rememberActive(reviewRuns, selectedScenario);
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
    if (text) sendManualMessage(text, recordStep);
    return;
  }
  const run = reviewRuns.get(selectedScenario);
  if (openedRecord || !run || run.state !== "waiting" || hasScriptedReply(run)) return;
  const value = replyInput.value.trim();
  if (!value) {
    replyInput.setCustomValidity(t("Enter a reply."));
    replyInput.reportValidity();
    return;
  }
  run.elapsed = Date.now() - run.started;
  replyLive(run, value);
  recordStep(run);
};

function launchRun(source?:ScenarioRun) {
  const key = selectedScenario;
  if (!liveBootstrap || !canLaunchLive()) return;
  const prior = reviewRuns.get(key);
  if (prior && !isTerminal(prior)) return;
  const started = Date.now();
  const turns = source?.parts[0].turns ?? previewTurns ?? scenarioTurns(key, started);
  const {locale, timeZone} = source?.liveOptions ?? liveBootstrap.settings;
  const run:ScenarioRun = {
    key, state:"running",
    id: crypto.randomUUID(),
    model: source?.model ?? selectedLiveModel(),
    liveOptions: {locale, timeZone},
    owner: liveOwner,
    ownerLabel: liveBootstrap.user.label,
    started, elapsed:0, dialogueLocale:"ru",
    messages:[], events:[], results:[], liveTurns:[],
    parts:[{turns}], inputs:[[]], playback:source?.inputs,
    autoReply: source?.autoReply ?? preferAutoReplies,
  };
  openedRecord = null;
  queueLiveMessage(run, turns[0]);
  reviewRuns.set(key, run);
  if (!source && previewTurns) messages.dataset.run = run.id;
  recordStep(run);
}

launchButton.onclick = () => launchRun();
repeatButton.onclick = () => { if (openedRecord) launchRun(openedRecord); };
stopButton.onclick = () => {
  const manual = reviewSection === "chat";
  const run = manual ? manualChat : reviewRuns.get(selectedScenario);
  if (!run || isTerminal(run) || run.stopRequested || (manual ? !run.pendingTurn : openedRecord)) return;
  if (run.pendingTurn) {
    run.stopRequested = true;
    clearTimeout(timers.get(run.id));
    timers.delete(run.id);
    run.pendingTurn.pollDelay = 0;
    run.pendingTurn.deadline = Math.min(run.pendingTurn.deadline ?? Infinity, Date.now() + 60_000);
    recordStep(run);
    return;
  }
  clearTimeout(timers.get(run.id));
  timers.delete(run.id);
  run.elapsed = Date.now() - run.started;
  run.state = "cancelled";
  if (!run.manual) delete run.draft;
  run.events.push({title:"Run stopped", data:{status:"cancelled"}, at:run.elapsed});
  recordStep(run);
};
function openArchivedRun(run:ScenarioRun) {
  navigateReview("scenarios");
  selectScenario(run.key, run);
  (repeatButton.hidden || repeatButton.disabled ? returnButton : repeatButton).focus();
}
function resetReviewHistory() {
  cancelArchivedChatLoad();
  for (const [key, run] of reviewRuns) {
    if (isTerminal(run)) reviewRuns.delete(key);
  }
  if (openedRecord) {
    selectScenario(selectedScenario);
  } else if (reviewSection === "scenarios") renderLaunch();
  if (!historyView.hidden) renderHistory();
  if (!statisticsView.hidden) renderAnalysis();
}
element("#history-items").onclick = (e) => {
  const button = (e.target instanceof Element ? e.target.closest<HTMLButtonElement>("button") : null);
  if (!button) return;
  if (button.hasAttribute("data-chat")) {
    const chat = storage.findArchivedChat(button.dataset.id!);
    if (chat) void openArchivedChat(chat, navigateReview);
    return;
  }
  const run = storage.findArchivedRun(button.dataset.id!);
  if (!run) return;
  openArchivedRun(run);
};
returnButton.onclick = () => {
  selectScenario(selectedScenario);
  (stopButton.hidden ? launchButton : stopButton).focus();
};

const sectionLinks = [...document.querySelectorAll<HTMLAnchorElement>(".activity-rail [data-section]")];
const sectionTitle = element("#section-title");
const sectionDrawer = element("#section-drawer");
const drawerBackdrop = element("#drawer-backdrop");
const reviewMain = element(".review-main");
const compactDrawer = matchMedia("(max-width: 720px)");
const drawerStateKey = (section:Section) => reviewStoragePrefix + "drawer." + section;
const sections = {
  chat: {title:"Chat", view:element("#view-chat"), render:renderManualChat},
  scenarios: {title: "Scenarios", view: element("#view-scenarios"), render: renderLaunch},
  statistics: {title: "Statistics", view: statisticsView, render: renderAnalysis},
  history: {title: "History", view: historyView, render: renderHistory},
  settings: {title: "Settings", view: settingsView, render: renderLiveSettingsLabels},
};
const conversationLayout = element("#conversation-layout");
let reviewSection:Section;
function isSection(key:string):key is Section {
  return Object.hasOwn(sections, key);
}

function renderSectionTitle() {
  const title = t(sections[reviewSection].title);
  sectionTitle.textContent = title;
  document.title = title + " · " + t("Souz");
}

function setSectionDrawer(open:boolean, rememberChoice = false) {
  let visible = false;
  for (const link of sectionLinks) {
    const menuId = link.getAttribute("aria-controls");
    if (!menuId) continue;
    const active = link.dataset.section === reviewSection;
    const expanded = open && active;
    if (active && rememberChoice)
      remember("sessionStorage", drawerStateKey(reviewSection), String(expanded));
    document.getElementById(menuId)!.hidden = !expanded;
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
  setSectionDrawer(false, true);
  sectionLinks.find((link) => link.dataset.section === reviewSection)?.focus({ preventScroll:true });
}

drawerBackdrop.onclick = dismissSectionDrawer;
compactDrawer.addEventListener("change", () => setSectionDrawer(!sectionDrawer.hidden));
sectionDrawer.addEventListener("click", (event) => {
  if (compactDrawer.matches && !sectionDrawer.hidden && (event.target instanceof Element ? event.target.closest<HTMLButtonElement>("#settings-menu button") : null))
    dismissSectionDrawer();
});
document.addEventListener("keydown", (event) => {
  if (event.key !== "Escape" || event.defaultPrevented || sectionDrawer.hidden || document.querySelector("dialog[open]")) return;
  if (!compactDrawer.matches && !sectionDrawer.contains(document.activeElement) &&
      !sectionLinks.some(link => link === document.activeElement)) return;
  event.preventDefault();
  dismissSectionDrawer();
});

function showReviewSection(section:Section, openDrawer?:boolean) {
  if (reviewSection === section) return;
  if (reviewSection === "history") cancelArchivedChatLoad();
  reviewSection = section;
  if (section === "chat") sections.chat.view.append(conversationLayout);
  else if (conversationLayout.parentElement !== sections.scenarios.view) peek.before(conversationLayout);
  for (const [key, info] of Object.entries(sections)) info.view.hidden = key !== section;
  for (const link of sectionLinks) {
    if (link.dataset.section === section) link.setAttribute("aria-current", "page");
    else link.removeAttribute("aria-current");
  }
  const savedDrawer = preference("sessionStorage", drawerStateKey(section));
  const defaultOpen = savedDrawer === null ? !compactDrawer.matches : savedDrawer === "true";
  setSectionDrawer(openDrawer ?? defaultOpen, openDrawer !== undefined);
  closeList();
  chatModelPicker.close();
  syncWorkspaceSelects();
  renderSectionTitle();
  sections[section].render();
  window.scrollTo(0, 0);
}

function navigateReview(section:Section, openDrawer?:boolean) {
  if (reviewSection === section) return;
  history.pushState(null, "", "#" + section);
  showReviewSection(section, openDrawer);
}

function restoreReviewSection() {
  const key = location.hash.slice(1);
  showReviewSection(isSection(key) ? key : "chat");
}

for (const link of sectionLinks) {
  link.addEventListener("click", (e) => {
    if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) return;
    e.preventDefault();
    const section = link.dataset.section;
    if (!section || !isSection(section)) return;
    const menuId = link.getAttribute("aria-controls");
    const switching = reviewSection !== section;
    if (switching) navigateReview(section, true);
    else if (menuId) setSectionDrawer(!!sectionDrawer.hidden, true);
    if (e.detail !== 0) return;
    if (menuId && !sectionDrawer.hidden)
      document.getElementById(menuId)!.querySelector<HTMLButtonElement>("button:not(:disabled, [hidden])")?.focus();
    else if (switching && !menuId) sectionTitle.focus();
  });
}
window.addEventListener("hashchange", restoreReviewSection);

suggestReply.onclick = () => {
  const run = reviewRuns.get(selectedScenario);
  if (openedRecord || run?.state !== "waiting") return;
  replyInput.value = proposedTurn(run) || "";
  replyInput.dispatchEvent(new Event("input"));
  replyInput.focus();
};
function showDemoEntry() {
  const entryKey = "souz.panel.demoEntered";
  if (preference("localStorage", entryKey)) return;
  const dialog = element<HTMLDialogElement>("#demo-entry");
  const entry = element<HTMLButtonElement>("#enter-demo");
  const status = element("#demo-entry-status");
  const logo = element(".demo-entry-logo", dialog);
  const languages = [...dialog.querySelectorAll<HTMLButtonElement>("[data-lang]")];
  const themeOptions = [...dialog.querySelectorAll<HTMLButtonElement>("[data-theme-option]")];
  const controls = [...languages, ...themeOptions, entry];
  let chosenLanguage = "ru";
  setReviewLanguage(chosenLanguage);
  dialog.addEventListener("cancel", (event) => event.preventDefault());
  for (const button of languages) {
    button.onclick = () => {
      chosenLanguage = button.dataset.lang!;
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
      const {settings: saved} = await api.save({interfaceLanguage:chosenLanguage});
      saveInterfaceLanguage(saved.interfaceLanguage);
    } catch (error) {
      if (errorCode(error) !== "saved_model_unavailable") {
        status.textContent = t("Could not save the language. Try again.");
        for (const button of controls) button.disabled = false;
        entry.focus();
        return;
      }
      saveInterfaceLanguage(chosenLanguage);
    }
    savePanelTheme();
    remember("localStorage", entryKey, "true");
    dialog.close();
    sectionTitle.focus({preventScroll:true});
  };
  dialog.showModal();
}
const reviewGuide = setupGuide({
  showReviewSection, setSectionDrawer, compactDrawer, currentSection:() => reviewSection,
  closePickers() { closeList(); chatModelPicker.close(); },
});

setupSelects();
setupTheme();
setupHistory(resetReviewHistory);
setupSettings(renderLaunch, setReviewLanguage, () =>
  manualChat?.state === "running" || [...reviewRuns.values()].some(run => !isTerminal(run)));

if (manualChat) scheduleStep(manualChat);
const restored = storage.restoreActive(reloading);
for (const run of restored?.activeRuns ?? []) {
  reviewRuns.set(run.key, run);
  scheduleStep(run);
}
if (restored) selectedScenario = restored.selectedKey;
renderScenarioPicker();
restoreReviewSection();
showDemoEntry();

function enterWorkspace() {
  loadSettings();
  reviewGuide.startIfNew();
}
const entry = element<HTMLDialogElement>("#demo-entry");
if (entry.open) entry.addEventListener("close", enterWorkspace, {once:true});
else enterWorkspace();
