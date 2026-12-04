"use strict";

const copyPrefix = "souz.review.v1." + demoActor + ".scenario.";
const copyForm = document.querySelector("#copy-form");
const copyDialog = document.querySelector("#copy-dialog");
let editingCopy = null;

function reviewName(key) {
  const scenario = scenarios[key];
  return scenario.base ? scenario.name : t(scenario.name);
}
function runName(run) {
  if (run.manual) return t("Chat");
  if (run.key === "sequence" && run.parts) return run.parts.map(partName).join(" → ");
  return run.scenarioCopy?.name ?? reviewName(run.key);
}
function validCopy(key, copy) {
  return /^personal-[a-f0-9-]{36}$/.test(key) && copy &&
    ["doctor", "film", "quick", ...Object.keys(flowTitles)].includes(copy.base) &&
    [copy.name, copy.prompt, copy.initial].every((s) => typeof s === "string" && s.trim()) &&
    Number.isInteger(copy.revision) && copy.revision > 0;
}
function installCopy(key, copy) {
  if (!validCopy(key, copy)) return;
  scenarios[key] = { ...scenarios[copy.base], ...copy };
  let option = options.find((o) => o.dataset.scenario === key);
  if (!option) {
    option = document.createElement("div");
    option.id = "option-" + key;
    option.dataset.scenario = key;
    option.setAttribute("role", "option");
    option.setAttribute("aria-selected", "false");
    options.push(option);
    list.append(option);
    bindOption(option);
  }
  option.textContent = copy.name;
}
function readCopies() {
  try {
    for (const key of Object.keys(localStorage)) {
      if (!key.startsWith(copyPrefix)) continue;
      try { installCopy(key.slice(copyPrefix.length), JSON.parse(localStorage.getItem(key))); }
      catch { /* Ignore an incomplete stored copy. */ }
    }
  } catch { /* Copies can still be created in memory. */ }
}
function snapshotCopy(key) {
  const { base, name, prompt, initial, revision } = scenarios[key];
  return base ? { base, name, prompt, initial, revision } : undefined;
}
function fillCopyFields(scenario) {
  const turns = flowTitles[copyForm.elements.base.value] && !scenario.base
    ? flowTurns(copyForm.elements.base.value, flowDates()) : [scenario.prompt, scenario.initial];
  copyForm.elements.prompt.value = turns[0];
  copyForm.elements.reply.value = turns[1];
}
function showCopyEditor(edit, opener) {
  const key = selected.dataset.scenario;
  const scenario = scenarios[key];
  editingCopy = edit ? key : null;
  copyForm.reset();
  copyForm.elements.base.disabled = edit;
  copyForm.elements.base.value = fixtureBase(key);
  copyForm.elements.name.value = edit ? scenario.name : "";
  fillCopyFields(scenario);
  for (const input of copyForm.elements) input.setCustomValidity?.("");
  document.querySelector("#copy-heading").textContent = t(edit ? "Edit copy" : "New scenario");
  if (liveOwner)
    document.querySelector("#copy-template-note").textContent = t("Later scripted messages come from the selected template.");
  openPanelDialog(copyDialog, opener);
}
document.querySelector("#create-copy").onclick = (event) => showCopyEditor(false, event.currentTarget);
document.querySelector("#edit-copy").onclick = (event) => showCopyEditor(true, event.currentTarget);
copyForm.elements.base.onchange = () => {
  fillCopyFields(scenarios[copyForm.elements.base.value]);
  copyForm.elements.reply.setCustomValidity("");
};
copyForm.oninput = (e) => e.target.setCustomValidity?.("");
copyForm.onsubmit = (e) => {
  e.preventDefault();
  const fields = copyForm.elements;
  for (const field of [fields.name, fields.prompt, fields.reply]) {
    if (!field.value.trim()) {
      field.setCustomValidity(t("Enter a value."));
      field.reportValidity();
      return;
    }
  }
  const base = fields.base.value;
  if (base === "doctor" && (!/^\d+$/.test(fields.reply.value.trim()) ||
      Number(fields.reply.value) < 1 || Number(fields.reply.value) > 1000000)) {
    fields.reply.setCustomValidity(t("Enter a budget from 1 to 1,000,000 RUB."));
    fields.reply.reportValidity();
    return;
  }
  const key = editingCopy || "personal-" + crypto.randomUUID();
  const copy = {
    base, name: fields.name.value.trim(), prompt: fields.prompt.value.trim(),
    initial: fields.reply.value.trim(), revision: (scenarios[key]?.revision || 0) + 1,
  };
  try { localStorage.setItem(copyPrefix + key, JSON.stringify(copy)); }
  catch { document.querySelector("#copy-storage-note").hidden = false; }
  installCopy(key, copy);
  if (isTerminal(reviewRuns.get(key))) reviewRuns.delete(key);
  copyDialog.close();
  selectOption(options.find((o) => o.dataset.scenario === key));
  trigger.focus();
};
window.addEventListener("storage", (e) => {
  if (!e.key?.startsWith(copyPrefix) || !e.newValue) return;
  readCopies();
  scenarioValue.textContent = selected.textContent;
  renderLaunch();
  if (!historyView.hidden) renderHistory();
  if (!statisticsView.hidden) renderAnalysis();
});

document.querySelector("#simple-mode").onclick = () => chooseScenario(lastSimple);
document.querySelector("#compound-mode").onclick = () => chooseScenario(document.querySelector("#option-sequence"));
function changeSequence() {
  remember("localStorage", sequenceKey, JSON.stringify(sequenceKeys));
  if (isTerminal(reviewRuns.get("sequence"))) reviewRuns.delete("sequence");
  renderLaunch();
}
document.querySelector("#append-part").onclick = () => {
  sequenceKeys.push("clinic");
  changeSequence();
  document.querySelector("#sequence-parts li:last-child select").focus();
};
function renderSequence(run, busy) {
  const locked = !!openedRecord || busy;
  const keys = locked && run?.parts ? run.parts.map((p) => p.key) : sequenceKeys;
  const parent = document.querySelector("#sequence-parts");
  const available = Object.keys(scenarios).filter((key) => key !== "doctor" && key !== "sequence");
  const signature = JSON.stringify([language, locked, keys, available.map(reviewName), run?.id]);
  if (parent.dataset.signature === signature) return;
  parent.dataset.signature = signature;
  document.querySelector("#append-part").hidden = locked;
  parent.replaceChildren(...keys.map((key, i) => {
    const row = document.createElement("li");
    const picker = document.createElement("select");
    picker.setAttribute("aria-label", t("Step") + " " + (i + 1));
    if (locked) {
      picker.add(new Option(partName(run.parts[i]), key));
      picker.disabled = true;
    } else for (const k of available) picker.add(new Option(reviewName(k), k));
    picker.value = key;
    picker.onchange = () => { sequenceKeys[i] = picker.value; changeSequence(); parent.children[i].querySelector("select").focus(); };
    row.append(picker);
    if (!locked) {
      for (const [delta, symbol, label] of [[-1,"↑","Move up"],[1,"↓","Move down"],[0,"×","Remove step"]]) {
        const b = document.createElement("button");
        b.type = "button"; b.textContent = symbol; b.title = t(label);
        b.setAttribute("aria-label", t(label) + " · " + (i + 1));
        b.disabled = delta === 0 ? keys.length <= 2 : !keys[i + delta];
        b.onclick = () => {
          if (delta) [sequenceKeys[i], sequenceKeys[i + delta]] = [sequenceKeys[i + delta], sequenceKeys[i]];
          else sequenceKeys.splice(i, 1);
          changeSequence();
          parent.children[Math.min(i + delta, sequenceKeys.length - 1)].querySelector("select").focus();
        };
        row.append(b);
      }
    }
    return row;
  }));
}
