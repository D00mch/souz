import { createCipheriv, createDecipheriv, createHash, randomBytes, randomUUID } from "node:crypto";
import { mkdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { join } from "node:path";
import { z } from "zod";
import { errorCode } from "../shared/panel.ts";

export const searchDraft = z.object({
  modelId:z.string().trim().min(1).max(200).regex(/^[^\s\x00-\x1f\x7f]+$/),
  apiKey:z.string().trim().min(1).max(4096).regex(/^[!-~]+$/),
  disableThinking:z.boolean().default(false),
});
export type SearchSettings = z.infer<typeof searchDraft>;

const directory = () => process.env.PANEL_SEARCH_DIR || join(homedir(), ".souz-panel", "search");
const file = (owner:string) => join(directory(), createHash("sha256").update(owner).digest("hex") + ".enc");

async function master(create:boolean) {
  const dir = process.env.PANEL_SEARCH_SECRET_DIR || join(homedir(), ".souz-panel", "secrets");
  const path = join(dir, "search.key");
  if (create) {
    await mkdir(dir, {recursive:true, mode:0o700});
    try {
      await writeFile(path, randomBytes(32), {flag:"wx", mode:0o600});
    } catch (error) {
      if (errorCode(error) !== "EEXIST") throw error;
    }
  }
  return readFile(path);
}

export async function readSearch(owner:string):Promise<SearchSettings|null> {
  let payload:Buffer;
  try {
    payload = await readFile(file(owner));
  } catch (error) {
    if (errorCode(error) === "ENOENT") return null;
    throw error;
  }
  const cipher = createDecipheriv("aes-256-gcm", await master(false), payload.subarray(0, 12));
  cipher.setAAD(Buffer.from(owner));
  cipher.setAuthTag(payload.subarray(12, 28));
  return searchDraft.parse(JSON.parse(Buffer.concat([cipher.update(payload.subarray(28)), cipher.final()]).toString()));
}

export async function saveSearch(owner:string, settings:SearchSettings) {
  const nonce = randomBytes(12);
  const cipher = createCipheriv("aes-256-gcm", await master(true), nonce);
  cipher.setAAD(Buffer.from(owner));
  const data = Buffer.concat([cipher.update(JSON.stringify(settings)), cipher.final()]);
  await mkdir(directory(), {recursive:true, mode:0o700});
  const path = file(owner);
  const tmp = path + "." + randomUUID();
  try {
    await writeFile(tmp, Buffer.concat([nonce, cipher.getAuthTag(), data]), {mode:0o600, flag:"wx"});
    await rename(tmp, path);
  } finally {
    await rm(tmp, {force:true});
  }
}

export function deleteSearch(owner:string) {
  return rm(file(owner), {force:true});
}

export async function searchAvailable(owner:string) {
  return readSearch(owner).then(Boolean).catch(() => false);
}
