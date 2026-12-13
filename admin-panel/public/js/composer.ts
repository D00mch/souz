import { element, cloneRow } from "./dom.ts";
import { type Run, type Outcome } from "./runs.ts";
import { t } from "./locale.ts";
import { renderAssistantMarkdown } from "./message-markdown.ts";

export const archiveCaption = element("#archive-caption");
export const stopButton = element<HTMLButtonElement>("#stop-run");
export const messages = element("#run-messages");
const thinkingBubble = cloneRow(element<HTMLTemplateElement>("#thinking-bubble"));
const thinkingDots = element(".thinking-dots", thinkingBubble);
const outcomeTemplate = element<HTMLTemplateElement>("#conversation-outcome");
const outcomeLabels = { completed:"Run completed", cancelled:"Run stopped", failed:"Execution failed" };
let renderedMessageCount = 0;
let renderedOutcomeCount = 0;
export const replyForm = element<HTMLFormElement>("#run-reply");
export const replyInput = element<HTMLTextAreaElement>("#reply-text");
export const replySubmit = element<HTMLButtonElement>('[type="submit"]', replyForm);
export const suggestReply = element<HTMLButtonElement>("#suggest-reply");
export function renderMessages(run:Partial<Run> & {messages:Run["messages"]}) {
  const viewport = element("#chat-scroll");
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
  const outcomes = run.outcomes ?? (run.state && run.state !== "running" && run.state !== "waiting" ? [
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
    if (run.dialogueLocale) body.lang = run.dialogueLocale;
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

function renderConversationOutcome(outcome:Outcome) {
  const row = cloneRow(outcomeTemplate);
  row.dataset.state = outcome.state;
  element(".outcome-label", row).textContent = t(outcomeLabels[outcome.state]);
  const detail = element(".outcome-detail", row);
  if (outcome.state === "failed" && outcome.detail) {
    detail.textContent = t(outcome.detail);
    detail.hidden = false;
  }
  return row;
}

export function setComposerMode(manual:boolean, { showReply = true, canReply = true } = {}) {
  replyForm.dataset.mode = manual ? "chat" : "scenario";
  element("#chat-status").hidden = !manual;
  if (manual) archiveCaption.hidden = true;
  replyInput.hidden = replySubmit.hidden = !showReply;
  replyInput.disabled = replySubmit.disabled = !canReply;
  replyInput.placeholder = t(manual ? "Message…" : "Reply…");
  replyInput.setAttribute("aria-label", t(manual ? "Message" : "Reply"));
  const caption = t(manual ? "Send message" : "Send reply");
  replySubmit.title = caption;
  replySubmit.setAttribute("aria-label", caption);
  stopButton.title = t(manual ? "Stop reply" : "Stop run");
  stopButton.setAttribute("aria-label", stopButton.title);
  suggestReply.hidden = manual || !showReply;
}

const nativeReplySizing = CSS.supports("field-sizing", "content");
let replyResizeFrame = 0;

export function fitReply() {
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

let replyFormWidth:number|undefined;
new ResizeObserver(([entry]) => {
  const width = entry.contentRect.width;
  if (width === replyFormWidth) return;
  replyFormWidth = width;
  fitReply();
}).observe(replyForm);
