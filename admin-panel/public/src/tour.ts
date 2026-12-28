import { element } from "./dom.ts";
import { t } from "./locale.ts";

type TourTarget = string|string[]|(()=>string);
export type TourStep = [TourTarget, string, string, (()=>void)?];

export function setupTour(tourSteps:TourStep[], onStart:()=>void, onClose:()=>void, contextTargets:(selector:TourTarget)=>string) {
  const dialog = element<HTMLDialogElement>("#tour");
  const focus = element<SVGSVGElement>("#tour-focus");
  const card = element("#tour-card");
  const launch = element<HTMLButtonElement>("#tour-launch");
  const previous = element<HTMLButtonElement>("#tour-prev");
  const next = element<HTMLButtonElement>("#tour-next");
  let tourIndex = 0;
  let opener:HTMLElement|null;

  function visibleTargets(selector:string) {
    return selector ? [...document.querySelectorAll(selector)].filter(element => element.getClientRects().length) : [];
  }

  function drawFocus(rects:DOMRect[]) {
    const holes = rects.map(rect =>
      `<rect x="${rect.left - 3}" y="${rect.top - 3}" width="${rect.width + 6}" height="${rect.height + 6}" rx="6"/>`,
    ).join("");
    focus.setAttribute("viewBox", `0 0 ${innerWidth} ${innerHeight}`);
    focus.innerHTML = `
      <mask id="tour-cutouts">
        <rect width="100%" height="100%" fill="white"/>
        <g fill="black">${holes}</g>
      </mask>
      <rect width="100%" height="100%" class="tour-shade" mask="url(#tour-cutouts)"/>
      <g class="tour-outline">${holes}</g>`;
  }

  function renderStep() {
    const [, title, copy] = tourSteps[tourIndex];
    element("#tour-count").textContent = tourIndex + 1 + " / " + tourSteps.length;
    element("#tour-title").textContent = t(title);
    element("#tour-copy").textContent = t(copy);
    previous.disabled = tourIndex === 0;
    next.textContent = t(tourIndex === tourSteps.length - 1 ? "Done" : "Next");
  }

  function placeTour() {
    if (!dialog.open) return;
    renderStep();
    const [selector] = tourSteps[tourIndex];
    const resolved = typeof selector === "function" ? selector() : selector;
    const targets = [resolved].flat().map(visibleTargets).find(matches => matches.length) ?? [];
    const margin = 8;
    if (!targets.length) {
      drawFocus([]);
      card.style.left = Math.max(margin, (innerWidth - card.offsetWidth) / 2) + "px";
      card.style.top = Math.max(margin, (innerHeight - card.offsetHeight) / 2) + "px";
      return;
    }

    targets[0].scrollIntoView({ block: "nearest", inline: "nearest" });
    const bounds = targets.map(target => target.getBoundingClientRect());
    const [leftEdge, topEdge, rightEdge, bottomEdge] = [
      Math.min(...bounds.map(rect => rect.left)), Math.min(...bounds.map(rect => rect.top)),
      Math.max(...bounds.map(rect => rect.right)), Math.max(...bounds.map(rect => rect.bottom)),
    ];
    const rect = new DOMRect(leftEdge, topEdge, rightEdge - leftEdge, bottomEdge - topEdge);
    const context = visibleTargets(contextTargets(selector))
      .filter(element => !targets.includes(element))
      .map(element => element.getBoundingClientRect());
    drawFocus([rect, ...context]);

    const maxLeft = innerWidth - card.offsetWidth - margin;
    const maxTop = innerHeight - card.offsetHeight - margin;
    const left = Math.max(margin, Math.min(rect.left, maxLeft));
    const top = Math.max(margin, Math.min(rect.top, maxTop));
    const below = rect.bottom + 10;
    const above = rect.top - card.offsetHeight - 10;
    const right = rect.right + 10;
    const leftOfTarget = rect.left - card.offsetWidth - 10;
    const nearby = [
      [left, below], [left, above], [right, top], [leftOfTarget, top],
    ].filter(([x, y]) => x >= margin && x <= maxLeft && y >= margin && y <= maxTop);
    const position = nearby.find(([x, y]) => context.every(other =>
      x >= other.right + 3 || y >= other.bottom + 3 ||
      x + card.offsetWidth <= other.left - 3 || y + card.offsetHeight <= other.top - 3,
    )) ?? nearby[0] ??
      [left, Math.max(margin, Math.min(below, maxTop))];
    card.style.left = position[0] + "px";
    card.style.top = position[1] + "px";
  }

  function prepareStep() {
    tourSteps[tourIndex][3]?.();
  }
  function startTour() {
    if (document.querySelector("dialog[open]")) return;
    opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    onStart();
    tourIndex = 0;
    prepareStep();
    renderStep();
    dialog.showModal();
    requestAnimationFrame(placeTour);
    next.focus();
  }
  launch.onclick = startTour;
  element<HTMLButtonElement>("#tour-skip").onclick = () => dialog.close();
  previous.onclick = () => {
    if (tourIndex > 0) tourIndex--;
    prepareStep();
    placeTour();
    if (previous.disabled) next.focus();
  };
  next.onclick = () => {
    if (tourIndex === tourSteps.length - 1) dialog.close();
    else {
      tourIndex++;
      prepareStep();
      placeTour();
    }
  };
  dialog.addEventListener("close", () => {
    onClose();
    (opener?.getClientRects().length ? opener : launch).focus({preventScroll:true});
  });
  window.addEventListener("resize", () => {
    if (!dialog.open) return;
    prepareStep();
    placeTour();
  });
  return {startTour, placeTour};
}
