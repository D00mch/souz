"use strict";

const demoGuideKey = "souz.review.v1." + demoActor + ".tour";
const liveGuideCookie = "souz_panel_tour=seen";
let guideStartView;

function showGuideSection(section, drawerOpen = false) {
  showReviewSection(section);
  setSectionDrawer(drawerOpen);
}

function showGuideSettings(category) {
  showSettingsCategory(category);
  showGuideSection("settings", !compactDrawer.matches);
}

const showGuideChat = () => showGuideSection("chat");
const guideSettingsMenuTarget = () => innerHeight < 640
  ? '#settings-menu [aria-pressed="true"]' : "#settings-menu button";
const liveGuideSteps = [
  [".activity-rail a", "Side menu",
    "Use this menu to chat with Souz, run scenarios, compare models in Statistics, reopen past runs in History, or change settings.",
    showGuideChat],
  ["#chat-model", "Choose a chat model",
    "Choose a model for a new conversation. If the list is empty, check Settings → Model.",
    showGuideChat],
  ["#run-reply", "Send a message",
    "Use the paper plane to send a message. The circular arrow starts a new chat and lets you choose another model.",
    showGuideChat],
  ["#run-details-heading", "Inspect the reply",
    "After a reply, open Run details to see the result, events, LLM usage and settings for that run.",
    showGuideChat],
  ["#scenario-trigger", "Run a ready-made scenario",
    "Choose a scenario and use Play below the conversation to start it. Use A to enable scripted replies, or answer yourself.",
    () => showGuideSection("scenarios")],
  ["#open-history", "Return to a previous run",
    "Open a previous chat or scenario run in History to revisit its conversation and details.",
    () => showGuideSection("history")],
  ["#view-statistics .stats-controls", "Compare models",
    "Filter by scenario and time period. Compare success rates for graded runs, execution time, tokens and cost when available.",
    () => showGuideSection("statistics")],
  [guideSettingsMenuTarget, "Settings",
    "The settings menu lets you configure the agent for your needs.",
    () => {
      showSettingsCategory("general");
      showGuideSection("settings", true);
    }],
  [["#stand-connections-heading", "#provider-heading"], "Add an external model",
    "Open Model → External connections to add a model using its API URL and key.",
    () => showGuideSettings("model")],
  ["#settings-agent .settings-prompt", "Set the system prompt",
    "Set a custom system prompt for the agent and select Save.",
    () => showGuideSettings("agent")],
  ["#mcp-add", "Connect an MCP server",
    "In MCP, add a server, enter its URL and select Connect.",
    () => showGuideSettings("mcp")],
  ["#tour-launch", "Replay the tour",
    "Use the question mark in the header to replay this tour at any time."],
];

const demoGuideSteps = [
  ["#scenario-trigger", "Choose a scenario", "Open the list and choose a scenario to see the conversation before the first model call."],
  ["#run-reply", "Run a conversation", "Start the demo and reply in Russian, or enable scripted replies. The run records the conversation and each model call."],
  ["#create-copy", "Make a personal copy", "Choose a template, name your scenario and edit the first message and scripted reply."],
  ["#open-history", "Reopen a run", "History keeps completed and stopped runs. Open one to inspect its messages, measurements and settings."],
  ["#open-models", "Compare models", "Compare the same scenarios across three demo models. Check the results when you want a success rate."],
];

const reviewGuide = setupTour(liveOwner ? liveGuideSteps : demoGuideSteps, () => {
  if (liveOwner) {
    guideStartView = {
      section: reviewSection,
      drawerOpen: !sectionDrawer.hidden,
      settings: settingsCategoryButtons.find(button => button.getAttribute("aria-pressed") === "true").dataset.settingsSection,
      scrollTop: window.scrollY,
    };
    closeList();
    chatModelPicker.close();
  } else {
    navigateReview("scenarios");
    if (compactDrawer.matches) setSectionDrawer(false);
    if (selectedScenario === "sequence") selectScenario(lastSimple);
    closeList();
  }
}, () => {
  if (liveOwner) {
    const secure = location.protocol === "https:" ? "; Secure" : "";
    document.cookie = liveGuideCookie + "; Max-Age=31536000; Path=/; SameSite=Lax" + secure;
    showSettingsCategory(guideStartView.settings);
    showGuideSection(guideStartView.section, guideStartView.drawerOpen);
    window.scrollTo(0, guideStartView.scrollTop);
  } else {
    remember("localStorage", demoGuideKey, "seen");
  }
}, selector => liveOwner && selector !== ".activity-rail a" && selector !== "#tour-launch"
  ? '.activity-rail [aria-current="page"], #settings-menu:not([hidden]) [aria-pressed="true"]' : "");

if (liveOwner) {
  void liveWorkspaceReady.then(() => {
    const seen = document.cookie.split(";").some(cookie => cookie.trim() === liveGuideCookie);
    if (!seen) reviewGuide.startTour();
  });
} else {
  document.addEventListener("DOMContentLoaded", () => {
    if (reviewSection === "scenarios" && !preference("localStorage", demoGuideKey)) reviewGuide.startTour();
  });
}
