"use strict";

const targetPicker = document.querySelector("#delivery-target");
const addressField = document.querySelector("#hook-url");
const secretField = document.querySelector("#hook-secret");
const hookKey = settingsPrefix + "delivery.";
const hookSecrets = new Map();
const recipientField = document.querySelector("#recipient-url");
const deliveryStates = new Map();
let outgoingRun;
let channel = preference("localStorage", hookKey + "channel") || "chat";
if (!["telegram", "vk"].includes(channel)) channel = "chat";
const addresses = Object.fromEntries(["telegram", "vk"].map((c) => [c, preference("localStorage", hookKey + c) || ""]));
const recipients = Object.fromEntries(["telegram", "vk"].map((c) => [c, preference("localStorage", hookKey + c + ".chat") || ""]));

function recipientAddress(raw, kind) {
  try {
    const url = new URL(raw);
    const hosts = kind === "telegram" ? ["t.me", "web.telegram.org"] : ["vk.com", "vk.me", "m.vk.com"];
    return url.protocol === "https:" && !url.username && !url.password && !url.port && hosts.includes(url.hostname)
      ? url.href : "";
  } catch { return ""; }
}

function hookAddress(raw) {
  if (!raw) return "";
  try {
    const url = new URL(raw);
    const local = ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname);
    if (url.protocol !== "https:" && !(local && url.protocol === "http:")) return "";
    if (url.username || url.password || url.search || url.hash || !/\/hooks\/[\w.-]+$/.test(url.pathname)) return "";
    return url.href;
  } catch { return ""; }
}
function deliveryDestination() {
  const url = hookAddress(addresses[channel]);
  return channel !== "chat" && url ? {channel, label: channel === "vk" ? "VK" : "Telegram", url,
    chat:recipientAddress(recipients[channel], channel)} : null;
}
function showDeliverySettings() {
  targetPicker.value = channel;
  syncWorkspaceSelect(targetPicker);
  document.querySelector("#hook-settings").hidden = channel === "chat";
  addressField.value = addresses[channel] || "";
  secretField.value = hookSecrets.get(channel + "|" + addressField.value) || "";
  recipientField.value = recipients[channel] || "";
  recipientField.placeholder = channel === "vk" ? "https://vk.com/im/…" : "https://t.me/…";
  document.querySelector("#recipient-error").hidden = true;
  document.querySelector("#hook-error").hidden = true;
}
targetPicker.onchange = () => {
  channel = targetPicker.value;
  remember("localStorage", hookKey + "channel", channel);
  showDeliverySettings();
};
addressField.oninput = () => {
  const raw = addressField.value.trim();
  const url = hookAddress(raw);
  addresses[channel] = url;
  remember("localStorage", hookKey + channel, url);
  secretField.value = hookSecrets.get(channel + "|" + url) || "";
  document.querySelector("#hook-error").hidden = !raw || !!url;
};
secretField.oninput = () => {
  const dest = deliveryDestination();
  if (dest) hookSecrets.set(channel + "|" + dest.url, secretField.value.trim());
};
recipientField.oninput = () => {
  const raw = recipientField.value.trim();
  recipients[channel] = recipientAddress(raw, channel);
  remember("localStorage", hookKey + channel + ".chat", recipients[channel]);
  document.querySelector("#recipient-error").hidden = !raw || !!recipients[channel];
};
showDeliverySettings();
window.addEventListener("storage", (e) => {
  if (!e.key?.startsWith(hookKey)) return;
  const field = e.key.slice(hookKey.length);
  if (field === "channel") channel = ["vk","telegram"].includes(e.newValue) ? e.newValue : "chat";
  else if (field in addresses) addresses[field] = hookAddress(e.newValue);
  else if (field.endsWith(".chat")) {
    const kind = field.slice(0, -5);
    if (kind in recipients) recipients[kind] = recipientAddress(e.newValue, kind);
  }
  showDeliverySettings();
  if (outgoingRun) renderOutgoing(outgoingRun);
});
function receiptKey(run, item) { return archivePrefix + run.id + ".hook." + item.step; }
function savedReceipt(key) {
  try { return JSON.parse(preference("localStorage", key)); }
  catch { return null; }
}
function renderOutgoing(run) {
  outgoingRun = run;
  const container = document.querySelector("#outgoing");
  container.hidden = !run?.deliveries?.length;
  if (container.hidden) return;
  const dst = run.environment.destination;
  container.replaceChildren(...run.deliveries.map((item) => {
    const key = receiptKey(run, item);
    const status = deliveryStates.get(key) || savedReceipt(key) || {};
    const box = document.createElement("div");
    const text = document.createElement("p");
    text.textContent = dst.label + " · " + partName(run.parts[item.step - 1]) + "\n" + item.links.join("\n");
    const btn = document.createElement("button");
    btn.type = "button";
    const matching = dst.url === deliveryDestination()?.url && dst.channel === channel;
    btn.disabled = !!status.id || !!status.busy || !matching;
    btn.textContent = t(status.id ? "Hook accepted" : status.busy ? "Sending…" : "Send via stand hook");
    btn.onclick = () => sendOutgoing(run, item);
    const note = document.createElement("small");
    note.setAttribute("role", "status");
    note.textContent = status.id ? t("Receipt") + " " + status.id + " · " + t("Check delivery in the destination chat.") :
      status.error || (!matching ? t("Select this hook in Settings to send.") : "");
    box.append(text, btn, note);
    const url = recipientAddress(dst.chat, dst.channel);
    if (url) {
      const link = document.createElement("a");
      link.href = url; link.target = "_blank"; link.rel = "noopener noreferrer";
      link.textContent = t("Open recipient chat");
      box.append(link);
    }
    return box;
  }));
}
async function sendOutgoing(run, item) {
  const dst = run.environment.destination;
  const key = receiptKey(run, item);
  const existing = deliveryStates.get(key) || savedReceipt(key);
  if (existing?.id || existing?.busy || dst.url !== deliveryDestination()?.url || dst.channel !== channel) return;
  deliveryStates.set(key, {busy:true});
  renderOutgoing(run);
  try {
    const headers = {"Content-Type":"application/json", "Idempotency-Key":run.id + "-" + item.step};
    const token = hookSecrets.get(channel + "|" + dst.url);
    if (token) headers.Authorization = "Bearer " + token;
    const response = await fetch(dst.url, {
      method:"POST", headers, credentials:"omit", redirect:"error", referrerPolicy:"no-referrer",
      signal:AbortSignal.timeout(15000),
      body:JSON.stringify({channel:dst.channel, text:item.links.join("\n"), links:item.links,
        scenario:run.parts[item.step - 1].base, runId:run.id, step:item.step}),
    });
    if (response.status !== 200 && response.status !== 202) throw Error("HTTP " + response.status);
    const data = await response.json();
    if (typeof data.receiptId !== "string" || !/^[a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12}$/i.test(data.receiptId)) throw Error();
    const result = {id:data.receiptId};
    deliveryStates.set(key, result);
    remember("localStorage", key, JSON.stringify(result));
  } catch (e) {
    const status = /^HTTP \d{3}$/.test(e.message) ? " (" + e.message + ")" : "";
    deliveryStates.set(key, {error:t("No receipt. Check the address, token and stand CORS settings.") + status});
  }
  if (outgoingRun?.id === run.id) renderOutgoing(outgoingRun);
}
