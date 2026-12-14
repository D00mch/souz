import { httpRequest, panelApi } from "./api.ts";
import { panelStorage } from "./storage.ts";
import { element } from "./dom.ts";

export const liveOwner = document.documentElement.dataset.localOwner!;
export const api = panelApi(httpRequest(liveOwner, location.origin));
export const storage = panelStorage(liveOwner, area => window[area], () => { element("#storage-note").hidden = false; });
export const {preference, remember, prefix:reviewStoragePrefix} = storage;
const navigation = performance.getEntriesByType("navigation")[0];
export const reloading = navigation instanceof PerformanceNavigationTiming && navigation.type === "reload";

export type Section = "chat"|"scenarios"|"settings"|"statistics"|"history";
