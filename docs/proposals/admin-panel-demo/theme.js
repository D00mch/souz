"use strict";

const themeKey = "souz.panel.theme";
const themes = ["light", "dark", "soyuz"];

function applyTheme(value) {
  const theme = themes.includes(value) ? value : "light";
  document.documentElement.dataset.theme = theme;
  for (const picker of document.querySelectorAll("[data-theme-picker]")) {
    picker.value = theme;
    if (typeof syncWorkspaceSelect === "function") syncWorkspaceSelect(picker);
  }
  for (const button of document.querySelectorAll("[data-theme-option]"))
    button.setAttribute("aria-pressed", String(button.dataset.themeOption === theme));
}

try { applyTheme(localStorage.getItem(themeKey)); }
catch { applyTheme("light"); }
document.addEventListener("DOMContentLoaded", () => {
  applyTheme(document.documentElement.dataset.theme);
  for (const picker of document.querySelectorAll("[data-theme-picker]"))
    picker.addEventListener("change", () => applyTheme(picker.value));
});
