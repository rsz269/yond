// Minimalistic REST + SSE client for localhost yondd.

const TOKEN = "yond-token"; // belongs to this port only, unlike a cookie
let signedOut = () => {};

export function onSignedOut(callback) {
  signedOut = callback;
}

/** Trades the code in a link from `yondd web` for a token. */
export async function signIn(code) {
  const res = await fetch("/api/sign-in", { method: "POST", body: JSON.stringify({ code }) });
  if (!res.ok) throw new ApiError(res.status, (await res.json()).error?.message);
  localStorage.setItem(TOKEN, (await res.json()).token);
}

export class ApiError extends Error {
  constructor(status, message, code = null) {
    super(message || `HTTP ${status}`);
    this.status = status;
    this.code = code;
  }
}

async function send(method, path, { body, signal, cache = "no-store" } = {}) {
  const headers = { Authorization: `Bearer ${localStorage.getItem(TOKEN) || ""}` };
  let payload;
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
    payload = JSON.stringify(body);
  }
  const res = await fetch(path, { method, headers, body: payload, cache, signal });
  if (res.ok) return res;
  if (res.status === 401) signedOut();
  const data = await res.json().catch(() => null);
  throw new ApiError(res.status, data?.error?.message || res.statusText || "Request failed", data?.error?.code ?? null);
}

async function request(method, path, body = undefined, signal = undefined) {
  return (await send(method, path, { body, signal })).json();
}

export const api = {
  info: () => request("GET", "/api/info"),
  folders: () => request("GET", "/api/folders"),
  sessions: () => request("GET", "/api/sessions"),
  newSession: (cwd, agent) => request("POST", "/api/sessions", agent ? { cwd, agent } : { cwd }),
  renameSession: (id, title) => request("POST", `/api/sessions/${encodeURIComponent(id)}/rename`, { title }),
  deleteSession: (id) => request("DELETE", `/api/sessions/${encodeURIComponent(id)}`),
  // Answered when the turn ends. Until then it takes one of the few connections that browsers allow, so better abort it
  // once the message has arrived; the turn goes on.
  prompt: (id, prompt, messageId, signal) => request("POST", `/api/sessions/${encodeURIComponent(id)}/prompt`, { prompt, messageId }, signal),
  cancel: (id) => request("POST", `/api/sessions/${encodeURIComponent(id)}/cancel`, {}),
  refresh: (id) => request("POST", `/api/sessions/${encodeURIComponent(id)}/refresh`, {}),
  options: (id) => request("GET", `/api/sessions/${encodeURIComponent(id)}/options`),
  setOption: (id, configId, value) => request("POST", `/api/sessions/${encodeURIComponent(id)}/options`, { configId, value }),
  usage: (id) => request("GET", `/api/sessions/${encodeURIComponent(id)}/usage`),
  answerPermission: (id, requestId, optionId) =>
    request("POST", `/api/sessions/${encodeURIComponent(id)}/permissions/${encodeURIComponent(requestId)}`, { optionId }),

  /** An address that an <img> can show. Needs URL.revokeObjectURL. */
  async picture(sessionId, pic, height = null) {
    const q = new URLSearchParams();
    if (pic.blob) q.set("blob", pic.blob);
    else if (pic.path) q.set("path", pic.path);
    if (height) q.set("height", String(height));
    const res = await send("GET", `/api/sessions/${encodeURIComponent(sessionId)}/picture?${q}`, { cache: "default" });
    return URL.createObjectURL(await res.blob());
  },

  streamSessions(handlers) {
    return openStream("/api/sessions/stream", ["sessions", "changed", "deleted", "agent"], handlers);
  },

  streamSession(id, getAfter, handlers) {
    const url = () => {
      const after = typeof getAfter === "function" ? getAfter() : getAfter || 0;
      return `/api/sessions/${encodeURIComponent(id)}/stream?after=${encodeURIComponent(String(after))}`;
    };
    return openStream(url, ["init", "update", "session", "deleted", "agent"], handlers);
  },
};

/**
 * Server-sent events, read with fetch, since an EventSource cannot send the token. A hidden tab lets go of them, and
 * catches up when it is shown again: browsers only allow six connections, for all tabs together.
 */
function openStream(url, events, handlers) {
  let timer = null;
  let attempt = 0;
  let abort = null;
  const delays = [500, 1000, 2000, 5000, 10000];

  const dispatch = (frame) => {
    let name = "message";
    let id = "";
    const data = [];
    for (const line of frame.split("\n")) {
      if (line.startsWith("event: ")) name = line.slice(7);
      else if (line.startsWith("id: ")) id = line.slice(4);
      else if (line.startsWith("data: ")) data.push(line.slice(6));
    }
    if (!data.length || !events.includes(name)) return;
    try {
      handlers[name]?.(JSON.parse(data.join("\n")), id);
    } catch (err) {
      console.error(err);
    }
  };

  const read = async (signal) => {
    const res = await send("GET", typeof url === "function" ? url() : url, { signal });
    attempt = 0;
    handlers.onOpen?.();
    const reader = res.body.pipeThrough(new TextDecoderStream()).getReader();
    let parts = []; // of a frame that is not complete yet
    for (;;) {
      const { done, value } = await reader.read();
      if (done || signal.aborted) return;
      // A frame's end can be cut in two.
      if (!value.includes("\n\n") && !(value.startsWith("\n") && parts.at(-1)?.endsWith("\n"))) {
        parts.push(value);
        continue;
      }
      const frames = (parts.join("") + value).split("\n\n");
      parts = [frames.pop()];
      for (const frame of frames) {
        if (signal.aborted) return;
        dispatch(frame);
      }
    }
  };

  const connect = async () => {
    const mine = (abort = new AbortController());
    try {
      await read(mine.signal);
    } catch (err) {
      if (err.status === 401) return; // the page says so
    }
    if (mine.signal.aborted) return; // closed, or hidden
    handlers.onError?.();
    timer = setTimeout(connect, delays[Math.min(attempt++, delays.length - 1)]);
  };

  const onVisibility = () => {
    clearTimeout(timer);
    abort?.abort();
    if (!document.hidden) connect();
  };

  document.addEventListener("visibilitychange", onVisibility);
  if (!document.hidden) connect();
  return {
    close() {
      document.removeEventListener("visibilitychange", onVisibility);
      clearTimeout(timer);
      abort?.abort();
    },
  };
}
