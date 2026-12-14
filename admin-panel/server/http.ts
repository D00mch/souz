export class RequestError extends Error {
  readonly status:number;
  readonly detail?:string;
  constructor(status:number, code:string, detail?:string) {
    super(code);
    this.status = status;
    this.detail = detail;
  }
}

// Count decoded bytes as they arrive, including responses without Content-Length.
export async function readJson(response:Response, maxBytes:number):Promise<unknown> {
  if (!response.body) throw new Error("empty_response");
  const chunks = [];
  let size = 0;
  for await (const chunk of response.body) {
    size += chunk.length;
    if (size > maxBytes) throw new Error("response_too_large");
    chunks.push(chunk);
  }
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
}

export function panelOrigins(port:number, configured?:string) {
  const local = ["localhost:" + port, "127.0.0.1:" + port];
  const origins = new Map(local.map((host) => [host, "http://" + host]));
  if (configured) {
    const url = new URL(configured);
    if (url.protocol !== "https:" || url.origin !== configured.replace(/\/$/, ""))
      throw new Error("PANEL_PUBLIC_ORIGIN must be an HTTPS origin.");
    origins.set(url.host, url.origin);
  }
  return origins;
}

export function modelUrlAllowed(url:URL, configured = process.env.PANEL_HTTP_MODEL_URLS) {
  if (url.protocol === "https:") return true;
  if (url.protocol !== "http:") return false;
  if (["127.0.0.1", "[::1]", "localhost"].includes(url.hostname)) return true;
  const exact = url.href.replace(/\/+$/, "");
  return (configured ?? "").split(",").some((entry) => entry.trim().replace(/\/+$/, "") === exact);
}
