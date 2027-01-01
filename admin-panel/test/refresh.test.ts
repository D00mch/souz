import assert from "node:assert/strict";
import test from "node:test";
import { replacementModels } from "../public/src/refresh.ts";
import { settings, settingsPatch } from "../shared/panel.ts";

test("replacing the MCP map preserves the provider of an existing OAuth connection", () => {
  const store = {enabled:true, description:"Store", url:"https://example.test/mcp", oauthProvider:"example"};
  const snapshot = settings.pick({mcp:true}).parse({mcp:{store}});
  const draft = {...snapshot.mcp, calendar:{enabled:false, description:"Calendar"}};
  assert.deepEqual(settingsPatch.parse({mcp:draft}).mcp?.store, store);
});

test("model recovery separates applied connections from previous aliases and excludes the missing model", () => {
  const item = {id:crypto.randomUUID(), alias:"new", modelId:"model", baseUrl:"https://example.test/v1",
    disableThinking:false};
  const candidates = [item, {...item, alias:"old"}];
  const {applied, previous} = replacementModels(candidates, "old", "old\nnew\nbuiltin");
  assert.deepEqual([...applied], [["new", "model · example.test"]]);
  assert.deepEqual(previous, ["builtin"]);
  assert.deepEqual(replacementModels([], "old", null).previous, []);
});
