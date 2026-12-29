import { activeStandModelLabels, type ConnectionState } from "../../shared/panel.ts";

export function replacementModels(items:ConnectionState["items"], missing:string, lastCatalog:string|null) {
  const applied = activeStandModelLabels(items.filter(item => item.alias !== missing));
  const previous = (lastCatalog ?? "").split("\n").filter(model => model && model !== missing && !applied.has(model));
  return {applied, previous};
}
