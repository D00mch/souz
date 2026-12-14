import { activeStandModelLabels, type ConnectionState } from "../../shared/panel.ts";

export function replacementModels(items:ConnectionState["items"], missing:string, lastCatalog:string|null) {
  const applied = activeStandModelLabels(items.filter(item => !item.pending && !item.pendingRemoval && item.alias !== missing));
  const previous = (lastCatalog ?? "").split("\n").filter(model => model && model !== missing && !applied.has(model));
  return {applied, previous};
}

// Ignore superseded reads, even when a newer request starts during a bootstrap refresh.
export function connectionRefresh(load:(current:()=>boolean)=>Promise<boolean>) {
  let timer:ReturnType<typeof setTimeout> | undefined;
  let generation = 0;
  async function refresh(retries = 40) {
    clearTimeout(timer);
    const request = ++generation;
    const current = () => generation === request;
    let pending = true;
    try {
      pending = await load(current);
    } finally {
      if (pending && retries > 0 && current())
        timer = setTimeout(() => { void refresh(retries - 1).catch(() => {}); }, 15_000);
    }
  }
  return refresh;
}
