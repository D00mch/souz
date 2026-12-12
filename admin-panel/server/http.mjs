export function panelOrigins(port, configured) {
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

export function modelUrlAllowed(url, configured = process.env.PANEL_HTTP_MODEL_URLS) {
  if (url.protocol === "https:") return true;
  if (url.protocol !== "http:") return false;
  if (["127.0.0.1", "[::1]", "localhost"].includes(url.hostname)) return true;
  const exact = url.href.replace(/\/+$/, "");
  return (configured ?? "").split(",").some((entry) => entry.trim().replace(/\/+$/, "") === exact);
}
