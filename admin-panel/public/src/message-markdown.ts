import { t } from "./locale.ts";

const assistantWebUrl = String.raw`https?://[^\s<>()]+(?:\([^()\s]*\)[^\s<>()]*)*`;
const assistantInline = new RegExp([
  String.raw`\x60(?<code>[^\x60\n]+)\x60`,
  String.raw`\*\*(?<bold>[^*\n]+)\*\*`,
  String.raw`__(?<alternateBold>[^_\n]+)__`,
  String.raw`\*(?!\s)(?<italic>[^*\n]+)(?<!\s)\*`,
  String.raw`(?<![\p{L}\p{N}])_(?!\s)(?<alternateItalic>[^_\n]+)(?<!\s)_(?![\p{L}\p{N}])`,
  String.raw`\[(?<label>[^\]\n]+)\]\((?<destination>${assistantWebUrl})\)`,
  String.raw`(?<bareUrl>${assistantWebUrl})`,
].join("|"), "giu");

function assistantLink(label:string, destination:string) {
  let url;
  try {
    url = new URL(destination);
  } catch {
    return document.createTextNode(label);
  }
  if (!["http:", "https:"].includes(url.protocol)) return document.createTextNode(label);
  const link = document.createElement("a");
  link.textContent = label;
  link.href = url.href;
  link.target = "_blank";
  link.rel = "noopener noreferrer";
  return link;
}

function appendAssistantInline(parent:HTMLElement, text:string) {
  let offset = 0;
  for (const match of text.matchAll(assistantInline)) {
    parent.append(text.slice(offset, match.index));
    const {code, bold, alternateBold, italic, alternateItalic, label, destination, bareUrl} = match.groups!;
    if (destination || bareUrl) {
      const url = destination ?? bareUrl.replace(/[.,!?;:]+$/, "");
      parent.append(assistantLink(label ?? url, url));
      if (bareUrl) parent.append(bareUrl.slice(url.length));
    } else {
      const element = document.createElement(code !== undefined ? "code" : bold || alternateBold ? "strong" : "em");
      element.textContent = code ?? bold ?? alternateBold ?? italic ?? alternateItalic;
      parent.append(element);
    }
    offset = match.index + match[0].length;
  }
  parent.append(text.slice(offset));
}

export function renderAssistantMarkdown(text:string) {
  const content = document.createDocumentFragment();
  let paragraph:string[] = [];
  let list:HTMLOListElement|HTMLUListElement|undefined;
  let fence:string|undefined;
  let code:string[] = [];

  function flushParagraph() {
    if (!paragraph.length) return;
    const element = document.createElement("p");
    appendAssistantInline(element, paragraph.join("\n"));
    content.append(element);
    paragraph = [];
  }

  function flushCode() {
    const block = document.createElement("pre");
    const literal = document.createElement("code");
    literal.textContent = code.join("\n");
    block.tabIndex = 0;
    block.setAttribute("role", "region");
    block.setAttribute("aria-label", t("Code block"));
    block.append(literal);
    content.append(block);
    code = [];
    fence = undefined;
  }

  for (const line of text.split(/\r?\n/)) {
    const marker = line.match(/^ {0,3}(`{3,}|~{3,})(.*)$/);
    if (fence) {
      if (marker && marker[1][0] === fence[0] && marker[1].length >= fence.length && !marker[2].trim()) flushCode();
      else code.push(line);
      continue;
    }

    const item = line.match(/^ {0,3}([-+*]|\d{1,9}[.)])[ \t]+(.+)$/);
    if (item) {
      flushParagraph();
      const ordered = /^\d/.test(item[1]);
      const tag = ordered ? "ol" : "ul";
      if (list?.localName !== tag) {
        list = document.createElement(tag);
        if (list instanceof HTMLOListElement) list.start = parseInt(item[1], 10);
        content.append(list);
      }
      const entry = document.createElement("li");
      appendAssistantInline(entry, item[2]);
      list.append(entry);
      continue;
    }

    list = undefined;
    const heading = line.match(/^ {0,3}(#{1,6})[ \t]+(.+)$/);
    if (marker || heading || !line.trim()) flushParagraph();
    if (marker) fence = marker[1];
    else if (heading) {
      const title = document.createElement("h" + Math.min(heading[1].length + 2, 6));
      appendAssistantInline(title, heading[2].replace(/\s+#+\s*$/, ""));
      content.append(title);
    } else if (line.trim()) paragraph.push(line);
  }
  if (fence) flushCode();
  flushParagraph();
  return content;
}
