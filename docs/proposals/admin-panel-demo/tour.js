"use strict";

function setupTour(tourSteps, onStart, onClose) {
  const $ = (selector) => document.querySelector(selector);
  let tourIndex = 0;
  function renderStep() {
    const [, title, copy] = tourSteps[tourIndex];
    $("#tour-count").textContent = tourIndex + 1 + " / " + tourSteps.length;
    $("#tour-title").textContent = t(title);
    $("#tour-copy").textContent = t(copy);
    $("#tour-prev").disabled = tourIndex === 0;
    $("#tour-next").textContent = t(tourIndex === tourSteps.length - 1 ? "Done" : "Next");
  }
  function placeTour() {
    if (!$("#tour").open) return;
    const [selector] = tourSteps[tourIndex];
    const target = $(selector);
    target.scrollIntoView({ block: "nearest", inline: "nearest" });
    const rect = target.getBoundingClientRect(),
      focus = $("#tour-focus"),
      card = $("#tour-card");
    Object.assign(focus.style, {
      left: rect.left - 3 + "px",
      top: rect.top - 3 + "px",
      width: rect.width + 6 + "px",
      height: rect.height + 6 + "px",
    });
    renderStep();
    card.style.left =
      Math.max(8, Math.min(rect.left, innerWidth - card.offsetWidth - 8)) + "px";
    card.style.top =
      Math.max(
        8,
        Math.min(
          innerHeight - card.offsetHeight - 8,
          rect.bottom + 10 + card.offsetHeight <= innerHeight
            ? rect.bottom + 10
            : rect.top - card.offsetHeight - 10,
        ),
      ) + "px";
  }
  function startTour() {
    onStart();
    tourIndex = 0;
    const el = $("#tour");
    renderStep();
    el.showModal();
    requestAnimationFrame(placeTour);
    $("#tour-next").focus();
  }
  $("#tour-launch").onclick = startTour;
  $("#tour-skip").onclick = () => $("#tour").close();
  $("#tour-prev").onclick = () => {
    if (tourIndex > 0) tourIndex--;
    placeTour();
  };
  $("#tour-next").onclick = () => {
    if (tourIndex === tourSteps.length - 1) $("#tour").close();
    else {
      tourIndex++;
      placeTour();
    }
  };
  $("#tour").addEventListener("close", () => {
    onClose();
    $("#tour-launch").focus();
  });
  window.addEventListener("resize", placeTour);
  return {startTour, placeTour};
}
