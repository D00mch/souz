import { element } from "./dom.ts";

export function setupWorkspacePicker(trigger:HTMLButtonElement, {choose, prepare, preview, leave, dismiss, reposition, related}:{
  choose:(option:HTMLElement)=>void, prepare?:()=>void, preview?:(option:HTMLElement)=>void,
  leave?:()=>void, dismiss?:()=>void, reposition?:()=>void, related?:HTMLElement,
}) {
  const root = trigger.closest(".workspace-picker")!;
  const list = document.getElementById(trigger.getAttribute("aria-controls")!)!;
  const selectable = '[role="option"]:not([hidden], [aria-disabled="true"])';
  const visibleOptions = () => [...list.querySelectorAll<HTMLElement>(selectable)];
  const dialog = root.closest("dialog");
  let active:HTMLElement|undefined;
  let listening:AbortController|undefined;
  let search = "";
  let lastTyped = 0;

  function position() {
    const {top, bottom} = root.getBoundingClientRect();
    const bounds = dialog?.getBoundingClientRect();
    const below = Math.min(innerHeight, bounds?.bottom ?? innerHeight) - bottom - 12;
    const above = top - Math.max(0, bounds?.top ?? 0) - 12;
    const opensAbove = below < 135 && above > below;
    list.classList.toggle("opens-above", opensAbove);
    list.style.setProperty("--picker-list-space", Math.max(0, opensAbove ? above : below) + "px");
    reposition?.();
  }

  function highlight(option:HTMLElement, showPreview:boolean, reveal = false) {
    active?.classList.remove("active");
    active = option;
    active.classList.add("active");
    trigger.setAttribute("aria-activedescendant", active.id);
    if (reveal) {
      const row = active.getBoundingClientRect();
      const viewport = list.getBoundingClientRect();
      if (row.top < viewport.top) list.scrollTop -= viewport.top - row.top + 3;
      else if (row.bottom > viewport.bottom) list.scrollTop += row.bottom - viewport.bottom + 3;
    }
    if (showPreview) preview?.(active);
  }

  function open(keyboard = false) {
    if (trigger.disabled) return;
    prepare?.();
    const options = visibleOptions();
    if (!options.length) return;
    list.hidden = false;
    trigger.setAttribute("aria-expanded", "true");
    position();
    highlight(options.find((option) => option.getAttribute("aria-selected") === "true") ?? options[0], keyboard, true);
    listening = new AbortController();
    const {signal} = listening;
    document.addEventListener("pointerdown", closeOutside, {signal});
    document.addEventListener("focusin", closeOutside, {signal});
    document.addEventListener("keydown", handleEscape, {signal});
    window.addEventListener("blur", close, {signal});
    window.addEventListener("resize", position, {signal});
    document.addEventListener("scroll", position, {capture:true, passive:true, signal});
    dialog?.addEventListener("close", close, {signal});
  }

  function close() {
    if (list.hidden) return;
    listening?.abort();
    list.hidden = true;
    trigger.setAttribute("aria-expanded", "false");
    trigger.removeAttribute("aria-activedescendant");
    active?.classList.remove("active");
    active = undefined;
    search = "";
    dismiss?.();
  }

  function select(option:HTMLElement) {
    close();
    choose(option);
  }

  trigger.onclick = () => (list.hidden ? open() : close());
  trigger.onkeydown = (event) => {
    if (event.key === "Tab") {
      close();
      return;
    }
    if (["Enter", " "].includes(event.key)) {
      event.preventDefault();
      if (list.hidden) open(true);
      else if (active) select(active);
      return;
    }
    if (!["ArrowDown", "ArrowUp", "Home", "End"].includes(event.key)) {
      if (event.key.length === 1 && !event.ctrlKey && !event.metaKey && !event.altKey) {
        event.preventDefault();
        if (list.hidden) open(true);
        const now = performance.now();
        search = (now - lastTyped < 700 ? search : "") + event.key.toLocaleLowerCase();
        lastTyped = now;
        const options = visibleOptions();
        const match = options.find((option) => option.textContent.trim().toLocaleLowerCase().startsWith(search)) ??
          options.find((option) => option.textContent.toLocaleLowerCase().includes(search));
        if (!list.hidden && match) highlight(match, true, true);
      }
      return;
    }
    event.preventDefault();
    if (list.hidden) {
      open(true);
      return;
    }
    const options = visibleOptions();
    let next = active ? options.indexOf(active) : -1;
    if (event.key === "Home") next = 0;
    else if (event.key === "End") next = options.length - 1;
    else next += event.key === "ArrowDown" ? 1 : -1;
    highlight(options[Math.max(0, Math.min(next, options.length - 1))], true, true);
  };

  const pointedOption = (event:MouseEvent) => event.target instanceof Element && event.target.closest<HTMLElement>(selectable);
  list.onpointerover = (event) => {
    const option = pointedOption(event);
    if (option && event.pointerType !== "touch" && !(event.relatedTarget instanceof Node && option.contains(event.relatedTarget))) highlight(option, true);
  };
  list.onpointerout = (event) => {
    const option = pointedOption(event);
    if (option && !(event.relatedTarget instanceof Node && option.contains(event.relatedTarget))) leave?.();
  };
  list.onmousedown = (event) => {
    if (pointedOption(event)) event.preventDefault();
  };
  list.onclick = (event) => {
    const option = pointedOption(event);
    if (option) select(option);
  };
  function handleEscape(event:KeyboardEvent) {
    if (event.key !== "Escape" || list.hidden) return;
    event.preventDefault();
    close();
  }
  function closeOutside(event:Event) {
    if (!(event.target instanceof Node)) return;
    if (!root.contains(event.target) && !related?.contains(event.target)) close();
  }
  return {close};
}

const workspaceSelects = new WeakMap<HTMLSelectElement,()=>void>();
let nextWorkspaceSelect = 0;

function styleWorkspaceSelect(select:HTMLSelectElement) {
  const id = "workspace-select-" + ++nextWorkspaceSelect;
  const root = document.createElement("div");
  root.className = "workspace-picker select-picker";
  root.innerHTML = '<button type="button" class="picker-trigger" role="combobox" aria-haspopup="listbox" aria-expanded="false">' +
    '<span class="picker-value"></span></button><div class="picker-list" role="listbox" hidden></div>';
  const trigger = element<HTMLButtonElement>("button", root);
  const list = element(".picker-list", root);
  const value = element(".picker-value", trigger);
  value.id = id + "-value";
  list.id = id + "-list";
  trigger.setAttribute("aria-controls", list.id);
  const labelledBy = select.getAttribute("aria-labelledby");
  if (labelledBy) {
    trigger.setAttribute("aria-labelledby", labelledBy + " " + value.id);
    list.setAttribute("aria-labelledby", labelledBy);
  } else {
    const label = select.getAttribute("aria-label") ?? "";
    trigger.setAttribute("aria-label", label);
    list.setAttribute("aria-label", label);
  }
  if (select.required) trigger.setAttribute("aria-required", "true");
  select.before(root);
  root.append(select);

  function optionNode(option:HTMLOptionElement) {
    const row = document.createElement("div");
    row.id = id + "-option-" + option.index;
    row.dataset.index = String(option.index);
    row.textContent = option.label;
    row.setAttribute("role", "option");
    row.setAttribute("aria-selected", String(option.selected));
    if (option.disabled || option.parentElement?.matches(":disabled")) row.setAttribute("aria-disabled", "true");
    return row;
  }

  function prepare() {
    list.replaceChildren();
    for (const child of select.children) {
      if (!(child instanceof HTMLOptionElement || child instanceof HTMLOptGroupElement) || child.hidden) continue;
      if (child instanceof HTMLOptionElement) {
        list.append(optionNode(child));
        continue;
      }
      const group = document.createElement("div");
      const label = document.createElement("div");
      group.setAttribute("role", "group");
      group.setAttribute("aria-label", child.label);
      label.className = "picker-group-label";
      label.setAttribute("aria-hidden", "true");
      label.textContent = child.label;
      group.append(label, ...[...child.querySelectorAll("option")].filter((option) => !option.hidden).map(optionNode));
      list.append(group);
    }
  }

  const picker = setupWorkspacePicker(trigger, {
    prepare,
    choose(option) {
      const index = Number(option.dataset.index);
      if (index === select.selectedIndex) return;
      select.selectedIndex = index;
      select.dispatchEvent(new Event("input", {bubbles:true}));
      select.dispatchEvent(new Event("change", {bubbles:true}));
      syncWorkspaceSelect(select);
    },
  });
  workspaceSelects.set(select, () => {
    root.hidden = select.hidden;
    trigger.disabled = select.matches(":disabled");
    value.textContent = select.selectedOptions[0]?.label ?? "";
    trigger.title = value.textContent;
    picker.close();
  });
  syncWorkspaceSelect(select);
}

export function syncWorkspaceSelect(select:HTMLSelectElement) {
  workspaceSelects.get(select)?.();
}

export function syncWorkspaceSelects(root:ParentNode = document) {
  root.querySelectorAll("select").forEach(syncWorkspaceSelect);
}

export function setupSelects() {
  document.querySelectorAll("select").forEach(styleWorkspaceSelect);
}
