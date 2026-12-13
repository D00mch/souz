import { syncWorkspaceSelect } from "./workspace-picker.ts";

export const themeKey = "souz.panel.theme";
export const themes = ["light", "dark", "soyuz"];

export function applyTheme(value?:string|null) {
  const theme = value && themes.includes(value) ? value : "light";
  document.documentElement.dataset.theme = theme;
  for (const picker of document.querySelectorAll<HTMLSelectElement>("[data-theme-picker]")) {
    picker.value = theme;
    syncWorkspaceSelect(picker);
  }
  for (const button of document.querySelectorAll<HTMLButtonElement>("[data-theme-option]"))
    button.setAttribute("aria-pressed", String(button.dataset.themeOption === theme));
}

export function setupTheme() {
  applyTheme(document.documentElement.dataset.theme);
  for (const picker of document.querySelectorAll<HTMLSelectElement>("[data-theme-picker]"))
    picker.addEventListener("change", () => applyTheme(picker.value));
}
