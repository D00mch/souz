import { z } from "zod";
import { bootstrap, cancellation, searchState, connectionReceipt, connectionState, createChat, events, execution, inspectionSettings,
  messages, panelError, settings, submitMessage, tester, type ConnectionDraft, type Settings } from "../../shared/panel.ts";

type Request = (path:string, method?:string, body?:object, signal?:AbortSignal)=>Promise<unknown>;

export function httpRequest(owner:string, origin:string):Request {
  return async (path, method = "GET", body, signal) => {
    const url = new URL("/api/" + path, origin);
    url.searchParams.set("owner", owner);
    const deadline = AbortSignal.timeout(100_000);
    const response = await fetch(url, {
      method, headers:body && {"Content-Type":"application/json"}, body:body && JSON.stringify(body),
      signal:signal ? AbortSignal.any([signal, deadline]) : deadline,
    });
    if (!response.ok) {
      const problem = panelError.safeParse(await response.json().catch(() => null)).data;
      throw Object.assign(new Error(problem?.detail || problem?.error || "backend_unavailable"),
        {code:problem?.error, status:response.status});
    }
    return response.json();
  };
}

function transientFailure(error:unknown) {
  if (!(error instanceof Error)) return false;
  if ("status" in error && typeof error.status === "number")
    return error.status === 408 || error.status === 429 || error.status >= 500;
  return error instanceof TypeError || error.name === "TimeoutError";
}

function retryDelay(ms:number, signal:AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    signal.throwIfAborted();
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", cancel);
      resolve();
    }, ms);
    function cancel() {
      clearTimeout(timer);
      reject(signal.reason);
    }
    signal.addEventListener("abort", cancel, {once:true});
  });
}

const executionRetryDelays = [500, 1000];
async function readExecution(request:Request, path:string, signal:AbortSignal) {
  for (let attempt = 0; ; attempt++) {
    signal.throwIfAborted();
    try {
      return execution.parse(await request(path, "GET", undefined, signal));
    } catch (error) {
      if (attempt >= executionRetryDelays.length || !transientFailure(error)) throw error;
      await retryDelay(executionRetryDelays[attempt], signal);
    }
  }
}

const id = z.object({id:z.string()});
const keys = z.object({providers:z.array(z.string()), configured:z.array(z.string())});
export function panelApi(request:Request) {
  return {
    bootstrap:async () => bootstrap.parse(await request("bootstrap")),
    testers:async () => z.object({items:z.array(tester)}).parse(await request("testers")),
    keys:async () => keys.parse(await request("provider-keys")),
    changeKey:async (provider:string, method:"PUT"|"DELETE", body?:{apiKey:string}) =>
      z.object({configured:z.boolean()}).parse(await request("provider-keys/" + provider, method, body)),
    settings:async (signal:AbortSignal) => inspectionSettings.parse(await request("settings", "GET", undefined, signal)),
    save:async (changes:Partial<Settings>) =>
      z.object({settings}).parse(await request("settings", "PATCH", changes)),
    checkMcp:async (draft:{serverId:string, server:Settings["mcp"][string]}) =>
      z.object({status:z.string()}).parse(await request("mcp/check", "POST", draft)),
    connections:async () => connectionState.parse(await request("model-connections")),
    checkConnection:async (draft:ConnectionDraft) =>
      connectionReceipt.parse(await request("model-connections/check", "POST", draft)),
    connection:async (suffix:string, method:"POST"|"PUT"|"DELETE", body?:ConnectionDraft) =>
      request("model-connections" + suffix, method, body),
    checkSearch:async (draft:Omit<ConnectionDraft,"baseUrl"|"receipt">, signal:AbortSignal) =>
      connectionReceipt.parse(await request("search/check", "POST", draft, signal)),
    search:async (method:"GET"|"PUT"|"DELETE", body?:Omit<ConnectionDraft,"baseUrl">) =>
      searchState.parse(await request("search", method, body)),
    create:async (body:z.infer<typeof createChat>, signal:AbortSignal) =>
      id.parse(await request("chats", "POST", body, signal)),
    submit:async (path:string, body:z.infer<typeof submitMessage>, signal:AbortSignal) =>
      z.object({execution:id}).parse(await request(path + "messages", "POST", body, signal)),
    cancel:async (path:string, body:z.infer<typeof cancellation>, signal:AbortSignal) => {
      await request(path + "cancel-active", "POST", body, signal);
    },
    events:async (path:string, query:URLSearchParams, signal:AbortSignal) =>
      events.parse(await request(path + "events?" + query, "GET", undefined, signal)),
    messages:async (path:string, query:URLSearchParams, signal:AbortSignal) =>
      messages.parse(await request(path + "messages?" + query, "GET", undefined, signal)),
    execution:(path:string, signal:AbortSignal) => readExecution(request, path, signal),
  };
}
export type PanelApi = ReturnType<typeof panelApi>;
