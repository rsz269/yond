// Minimalistic REST + SSE client for localhost yondd.

export class ApiError extends Error {
  constructor(status, message, code = null) {
    super(message || `HTTP ${status}`);
    this.status = status;
    this.code = code;
  }
}

async function request(method, path, body = undefined) {
  const headers = {};
  if (method !== "GET" && method !== "HEAD") headers["X-Yond"] = "1";
  let payload;
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
    payload = JSON.stringify(body);
  }
  const res = await fetch(path, { method, headers, body: payload, cache: "no-store" });
  const text = await res.text();
  let data = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = null;
    }
  }
  if (!res.ok) {
    throw new ApiError(res.status, data?.error?.message || res.statusText || "Request failed", data?.error?.code ?? null);
  }
  return data;
}

export const api = {
  info: () => request("GET", "/api/info"),
  folders: () => request("GET", "/api/folders"),
  sessions: () => request("GET", "/api/sessions"),
  newSession: (cwd, agent) => request("POST", "/api/sessions", agent ? { cwd, agent } : { cwd }),
  deleteSession: (id) => request("DELETE", `/api/sessions/${encodeURIComponent(id)}`),
  prompt: (id, prompt, messageId) => request("POST", `/api/sessions/${encodeURIComponent(id)}/prompt`, { prompt, messageId }),
  cancel: (id) => request("POST", `/api/sessions/${encodeURIComponent(id)}/cancel`, {}),
  refresh: (id) => request("POST", `/api/sessions/${encodeURIComponent(id)}/refresh`, {}),
  options: (id) => request("GET", `/api/sessions/${encodeURIComponent(id)}/options`),
  setOption: (id, configId, value) => request("POST", `/api/sessions/${encodeURIComponent(id)}/options`, { configId, value }),
  usage: (id) => request("GET", `/api/sessions/${encodeURIComponent(id)}/usage`),
  answerPermission: (id, requestId, optionId) =>
    request("POST", `/api/sessions/${encodeURIComponent(id)}/permissions/${encodeURIComponent(requestId)}`, { optionId }),

  pictureUrl(sessionId, pic, height = null) {
    const q = new URLSearchParams();
    if (pic.blob) q.set("blob", pic.blob);
    else if (pic.path) q.set("path", pic.path);
    if (height) q.set("height", String(height));
    return `/api/sessions/${encodeURIComponent(sessionId)}/picture?${q.toString()}`;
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

function openStream(url, events, handlers) {
  let closed = false;
  let source = null;
  let timer = null;
  let attempt = 0;
  const delays = [500, 1000, 2000, 5000, 10000];

  const connect = () => {
    if (closed) return;
    source = new EventSource(typeof url === "function" ? url() : url);
    source.onopen = () => {
      attempt = 0;
      handlers.onOpen?.();
    };
    for (const name of events) {
      source.addEventListener(name, (ev) => {
        try {
          handlers[name]?.(JSON.parse(ev.data), ev.lastEventId);
        } catch {
          // ignore malformed frames
        }
      });
    }
    source.onerror = () => {
      if (closed) return;
      source.close();
      source = null;
      handlers.onError?.();
      const wait = delays[Math.min(attempt++, delays.length - 1)];
      timer = setTimeout(connect, wait);
    };
  };

  connect();
  return {
    close() {
      closed = true;
      if (timer) clearTimeout(timer);
      if (source) source.close();
    },
  };
}
