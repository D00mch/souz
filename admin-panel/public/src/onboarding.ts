import { type Section } from "./context.ts";
import { element } from "./dom.ts";
import { showSettingsCategory, settingsCategoryButtons } from "./workspace.ts";
import { setupTour, type TourStep } from "./tour.ts";

export function setupGuide({showReviewSection, setSectionDrawer, closePickers, currentSection, compactDrawer}:{
  showReviewSection:(section:Section)=>void, setSectionDrawer:(open:boolean)=>void, closePickers:()=>void,
  currentSection:()=>Section, compactDrawer:MediaQueryList,
}) {
  const liveGuideCookie = "souz_panel_tour=seen";
  let guideStartView:{section:Section, drawerOpen:boolean, settings:string, scrollTop:number};

  function showGuideSection(section:Section, drawerOpen = false) {
    showReviewSection(section);
    setSectionDrawer(drawerOpen);
  }

  function showGuideSettings(category:string) {
    showSettingsCategory(category);
    showGuideSection("settings", !compactDrawer.matches);
  }

  const showGuideChat = () => showGuideSection("chat");
  const guideSettingsMenuTarget = () => innerHeight < 640
    ? '#settings-menu [aria-pressed="true"]' : "#settings-menu button";
  const guideSteps:TourStep[] = [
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
      "Filter by scenario and time period. Compare success rates, run duration and token usage.",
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

  const reviewGuide = setupTour(guideSteps, () => {
    guideStartView = {
      section: currentSection(),
      drawerOpen: !element("#section-drawer").hidden,
      settings: settingsCategoryButtons.find(button => button.getAttribute("aria-pressed") === "true")?.dataset.settingsSection ?? "general",
      scrollTop: window.scrollY,
    };
    closePickers();
  }, () => {
    const secure = location.protocol === "https:" ? "; Secure" : "";
    document.cookie = liveGuideCookie + "; Max-Age=31536000; Path=/; SameSite=Lax" + secure;
    showSettingsCategory(guideStartView.settings);
    showGuideSection(guideStartView.section, guideStartView.drawerOpen);
    window.scrollTo(0, guideStartView.scrollTop);
  }, selector => selector !== ".activity-rail a" && selector !== "#tour-launch"
    ? '.activity-rail [aria-current="page"], #settings-menu:not([hidden]) [aria-pressed="true"]' : "");

  function startIfNew() {
    const seen = document.cookie.split(";").some(cookie => cookie.trim() === liveGuideCookie);
    if (!seen) reviewGuide.startTour();
  }
  return {startIfNew, placeTour:reviewGuide.placeTour};
}
