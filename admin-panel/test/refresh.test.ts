import assert from "node:assert/strict";
import test from "node:test";
import { replacementModels } from "../public/src/refresh.ts";

test("model recovery separates applied connections from previous aliases and excludes the missing model", () => {
  const item = {id:crypto.randomUUID(), alias:"new", modelId:"model", baseUrl:"https://example.test/v1",
    disableThinking:false};
  const candidates = [item, {...item, alias:"old"}];
  const {applied, previous} = replacementModels(candidates, "old", "old\nnew\nbuiltin");
  assert.deepEqual([...applied], [["new", "model · example.test"]]);
  assert.deepEqual(previous, ["builtin"]);
  assert.deepEqual(replacementModels([], "old", null).previous, []);
});
