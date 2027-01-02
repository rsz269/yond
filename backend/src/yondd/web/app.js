// Main UI controller for yond web client (pure JS ES modules, zero dependencies).

import { ApiError, api, onSignedOut, signIn } from "./api.js";
import { Conversation } from "./conversation.js";
import { LANGUAGES, applyI18n, getLanguage, getPreference, setLanguage, t, tPlural } from "./i18n.js";
import { clean, linkedPictures, renderBlock } from "./markdown.js";

const OLD_MS = 48 * 60 * 60 * 1000; // as in the Android app
const MAX_ATTACHED = 10;
const MAX_SENT_PX = 2400;
const THOUGHTS = "yond-thoughts"; // whether to show what the agents think; for this browser, not for a conversation
const RESEND_MS = 2000;
const ACCEPT_ALL_ID = "_yond/accept_all";
const COALESCE_ID = "_yond/coalesce";
const ACCEPT_MODES = new Set(["accept-edits", "acceptEdits"]);

const $ = (id) => document.getElementById(id);

const state = {
  info: null,
  online: false,
  sessions: [],
  sessionsLoaded: false,
  showOlder: false,
  sessionsStream: null,
  active: null, // { id, cwd, agent, conv, stream, creating, loading, outgoing, attached, limits, settings, choosing, error, answered, limitsTimer }
  following: true,
  pendingDelete: null,
  pendingRename: null,
};

// --- Helpers ---

function sessionPlace(s) {
  const folder = s._meta?.folder;
  if (folder) return clean(folder);
  const cwd = s.cwd || "";
  return clean(cwd.replace(/\/+$/, "").split("/").pop() || cwd);
}

function folderPlace(f) {
  return clean(f.folder || f.cwd.replace(/\/+$/, "").split("/").pop() || f.cwd);
}

function isOld(s, nowMs) {
  const t = Date.parse(s.updatedAt || "");
  if (!Number.isFinite(t)) return false;
  return nowMs - t > OLD_MS && !s._meta?.running && !(s._meta?.pendingPermissions > 0) && !s._meta?.terminal && !(s._meta?.backgroundShells > 0);
}

function relativeAge(iso) {
  const tMs = Date.parse(iso || "");
  if (!Number.isFinite(tMs)) return "";
  const sec = Math.max(0, Math.floor((Date.now() - tMs) / 1000));
  if (sec < 60) return t("justNow");
  const min = Math.floor(sec / 60);
  if (min < 60) return t("minutesAgo", { n: min });
  const hr = Math.floor(min / 60);
  if (hr < 24) return t("hoursAgo", { n: hr });
  const days = Math.floor(hr / 24);
  if (days < 30) return t("daysAgo", { n: days });
  return new Date(tMs).toLocaleDateString(getLanguage());
}

let toastTimer = null;
function toast(msg) {
  const el = $("toast");
  el.textContent = msg;
  el.classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.add("hidden"), 2400);
}

async function copyText(text, btn) {
  try {
    await navigator.clipboard.writeText(text);
    if (btn) {
      const prev = btn.textContent;
      btn.textContent = t("copied");
      setTimeout(() => (btn.textContent = prev), 1200);
    } else {
      toast(t("copied"));
    }
  } catch {
    toast(t("couldNotCopy"));
  }
}

function genId() {
  if (crypto?.randomUUID) return crypto.randomUUID();
  return `${Date.now()}-${Math.random().toString(16).slice(2)}`;
}

// --- Server & Session List ---

/** What to say while the first agent starts; null if it has. Others start when needed, and have nothing to do with it. */
function agentStarting(ofAgent = null) {
  const now = state.info?.agent;
  const first = state.info?.agents?.[0];
  if (!now || now.ready || (ofAgent && first && ofAgent !== first.name && ofAgent !== first.id)) return null;
  return t(now.name ? "agentRestarting" : "agentStarting", { agent: first?.id || "agy" });
}

function updateServerStatus() {
  const el = $("server-status");
  if (!state.online) {
    el.textContent = t("reconnecting");
    el.classList.add("warn");
  } else if (agentStarting()) {
    el.textContent = agentStarting();
    el.classList.add("warn");
  } else {
    el.textContent = state.info?.serverName || "localhost";
    el.classList.remove("warn");
  }
}

function renderSessions() {
  const list = $("sessions-list");
  const empty = $("sessions-empty");
  list.textContent = "";

  if (!state.sessionsLoaded) {
    empty.textContent = t("loading");
    empty.classList.remove("hidden");
    return;
  }
  if (!state.sessions.length) {
    empty.textContent = t("noConversations");
    empty.classList.remove("hidden");
    return;
  }
  empty.classList.add("hidden");

  const sorted = [...state.sessions].sort((a, b) => String(b.updatedAt || "").localeCompare(String(a.updatedAt || "")));
  const now = Date.now();
  const recent = [];
  const older = [];
  for (const s of sorted) (isOld(s, now) ? older : recent).push(s);

  const addRow = (s) => {
    const row = document.createElement("div");
    row.className = "session-row" + (state.active?.id === s.sessionId ? " active" : "");
    row.addEventListener("click", () => openExisting(s));

    const body = document.createElement("div");
    body.className = "session-body";

    const title = document.createElement("div");
    title.className = "session-title";
    title.textContent = clean(s.title || "").replace(/\n/g, " ").trim() || t("untitled");

    const folder = document.createElement("div");
    folder.className = "session-folder";
    folder.textContent = sessionPlace(s);

    const meta = document.createElement("div");
    meta.className = "session-meta";
    const m = s._meta || {};
    const shells = Number(m.backgroundShells || 0);
    const shellsText = shells > 0 ? tPlural("shellsRunning", shells) : null;
    let statusText = null;
    if (m.pendingPermissions > 0) {
      statusText = t("statusAsking");
      meta.classList.add("asking");
    } else if (m.running) {
      statusText = t("statusWorking");
      meta.classList.add("running");
    } else if (m.terminal) {
      statusText = t("statusTerminal");
      meta.classList.add("terminal");
    } else if (shellsText) {
      statusText = `● ${shellsText}`;
      meta.classList.add("running");
    }
    const parts = [statusText, statusText !== `● ${shellsText}` ? shellsText : null, m.agent ? clean(m.agent) : null, relativeAge(s.updatedAt)].filter(Boolean);
    meta.textContent = parts.join(" · ");

    body.append(title, folder, meta);

    const actions = document.createElement("div");
    actions.className = "session-actions";

    const ren = document.createElement("button");
    ren.type = "button";
    ren.className = "session-rename";
    ren.title = t("renameTitle");
    ren.textContent = "✎";
    ren.addEventListener("click", (ev) => {
      ev.stopPropagation();
      openRenameDialog(s);
    });

    const del = document.createElement("button");
    del.type = "button";
    del.className = "session-del";
    del.title = t("deleteTitle");
    del.textContent = "×";
    del.addEventListener("click", (ev) => {
      ev.stopPropagation();
      confirmDelete(s);
    });

    actions.append(ren, del);
    row.append(body, actions);
    list.append(row);
  };

  for (const s of recent) addRow(s);
  if (older.length) {
    const toggle = document.createElement("button");
    toggle.type = "button";
    toggle.className = "older-toggle";
    const label = tPlural("olderConversations", older.length);
    toggle.textContent = (state.showOlder ? "▾ " : "▸ ") + label;
    toggle.addEventListener("click", () => {
      state.showOlder = !state.showOlder;
      renderSessions();
    });
    list.append(toggle);
    if (state.showOlder) for (const s of older) addRow(s);
  }
}

function upsertSession(session) {
  const idx = state.sessions.findIndex((s) => s.sessionId === session.sessionId);
  if (idx >= 0) {
    const prevSeq = state.sessions[idx]._meta?.lastSeq || 0;
    const nextSeq = session._meta?.lastSeq || 0;
    if (nextSeq >= prevSeq) state.sessions[idx] = session;
  } else {
    state.sessions.push(session);
  }
  renderSessions();
}

function removeSession(sessionId) {
  saveDraft({ id: sessionId }, "");
  state.sessions = state.sessions.filter((s) => s.sessionId !== sessionId);
  renderSessions();
  if (state.active?.id === sessionId) {
    closeActive();
    toast(t("conversationDeleted"));
  }
}

async function refreshSessions() {
  try {
    const data = await api.sessions();
    state.sessions = data.sessions || [];
    state.sessionsLoaded = true;
    renderSessions();
  } catch (err) {
    toast(err.message || t("couldNotRefresh"));
  }
}

// --- Active Conversation Lifecycle ---

// What is in the message input, for each conversation, and for a new one by its folder and agent.
const draftKey = (chat) => `yond-draft:${chat.id || `new:${chat.agent || ""}:${chat.cwd}`}`;
const draftOf = (chat) => localStorage.getItem(draftKey(chat)) || "";

function saveDraft(chat, text) {
  try {
    if (text.trim()) localStorage.setItem(draftKey(chat), text);
    else localStorage.removeItem(draftKey(chat));
  } catch {
    // no room; then it is only in the input
  }
}

/** Whatever changes it. */
function setInput(chat, text) {
  $("message-input").value = text;
  autoSizeInput();
  saveDraft(chat, text);
}

function closeActive() {
  const cur = state.active;
  if (!cur) return;
  if (cur.rendering) cancelAnimationFrame(cur.rendering);
  cur.stream?.close();
  clearInterval(cur.limitsTimer);
  state.active = null;
  $("chat-pane").classList.add("hidden");
  $("welcome").classList.remove("hidden");
  $("app").classList.remove("in-chat");
  if (location.hash) history.replaceState(null, "", "#");
  renderSessions();
}

function openConversation(id, cwd, agent, initialSession = null) {
  if (id && state.active?.id === id) {
    $("app").classList.add("in-chat");
    return;
  }
  closeActive();
  const conv = new Conversation(cwd);
  if (initialSession) conv.applySession(initialSession);

  const chat = {
    id,
    cwd,
    agent,
    conv,
    stream: null,
    creating: null,
    loading: Boolean(id),
    outgoing: [],
    attached: [],
    limits: [],
    settings: null,
    choosing: false,
    error: null,
    answered: null,
    askedId: null,
    ask: { id: null, step: 0, answers: [], dismissedId: null },
    entries: [],
    limitsTimer: null,
  };
  state.active = chat;
  state.following = true;
  pinned = { top: 0, height: 0 };

  $("transcript-items").textContent = "";
  $("transcript-outgoing").textContent = "";
  $("transcript").scrollTop = 0;
  $("welcome").classList.add("hidden");
  $("chat-pane").classList.remove("hidden");
  $("app").classList.add("in-chat");
  $("message-input").value = draftOf(chat);
  autoSizeInput();

  if (!id) {
    history.replaceState(null, "", `#/new/${encodeURIComponent(cwd)}/${encodeURIComponent(agent || "")}`);
    ensureSession(chat).catch((err) => {
      if (state.active === chat) {
        chat.error = err.message;
        renderChatStatus();
      }
    });
  }
  if (id) {
    history.replaceState(null, "", `#/session/${encodeURIComponent(id)}`);
    startFollowing(chat);
  }
  renderSessions();
  renderChatStatus();
  renderTranscript(true);
  $("message-input").focus();
}

function openExisting(session) {
  openConversation(session.sessionId, session.cwd, null, session);
}

/** Once for all events that come before the next frame: a long conversation has thousands. */
function renderSoon(chat) {
  if (chat.rendering) return;
  chat.rendering = requestAnimationFrame(() => {
    chat.rendering = null;
    if (state.active !== chat) return;
    pruneArrivedOutgoing(chat);
    renderTranscript(false);
    renderChatStatus();
  });
}

function startFollowing(chat) {
  chat.stream?.close();
  chat.stream = api.streamSession(
    chat.id,
    () => chat.conv.lastSeq,
    {
      init(data) {
        if (state.active !== chat) return;
        if (data.reset) {
          chat.conv.reset();
          chat.entries = [];
          $("transcript-items").textContent = "";
        }
        if (data.session) chat.conv.applySession(data.session);
        if (chat.conv.complete) {
          chat.loading = false;
          chat.error = null;
        }
        renderTranscript(false);
        renderChatStatus();
      },
      update(data) {
        if (state.active !== chat) return;
        const wasRunning = chat.conv.running;
        chat.conv.applyEvent(data.seq, data.update);
        if (wasRunning && !chat.conv.running) fetchUsage(chat);
        if (!chat.conv.complete) return;
        chat.loading = false;
        chat.error = null;
        renderSoon(chat);
      },
      session(data) {
        if (state.active !== chat) return;
        const wasRunning = chat.conv.running;
        if (data.session) chat.conv.applySession(data.session);
        if (wasRunning && !chat.conv.running) fetchUsage(chat);
        if (!chat.conv.complete) return renderChatStatus();
        chat.loading = false;
        renderTranscript(false);
        renderChatStatus();
      },
      deleted() {
        if (state.active !== chat) return;
        closeActive();
        toast(t("conversationDeleted"));
      },
      agent(agentState) {
        if (state.info) state.info.agent = agentState;
        updateServerStatus();
        renderChatStatus();
      },
    },
  );
  fetchUsage(chat);
  clearInterval(chat.limitsTimer);
  chat.limitsTimer = setInterval(() => fetchUsage(chat), 60_000);
}

async function ensureSession(chat) {
  if (chat.id) return chat.id;
  if (chat.creating) return chat.creating;
  chat.creating = api
    .newSession(chat.cwd, chat.agent)
    .then((created) => {
      const s = created.session;
      const draft = state.active === chat ? $("message-input").value : draftOf(chat);
      saveDraft(chat, "");
      chat.id = s.sessionId;
      saveDraft(chat, draft);
      chat.conv.applySession(s);
      upsertSession(s);
      if (state.active !== chat) return chat.id;
      history.replaceState(null, "", `#/session/${encodeURIComponent(chat.id)}`);
      startFollowing(chat);
      renderChatStatus();
      return chat.id;
    })
    .finally(() => {
      chat.creating = null;
    });
  return chat.creating;
}

function pruneArrivedOutgoing(chat) {
  const before = chat.outgoing.length;
  for (const m of chat.outgoing) if (chat.conv.hasMessage(m.id)) m.abort.abort();
  chat.outgoing = chat.outgoing.filter((m) => !chat.conv.hasMessage(m.id));
  if (chat.outgoing.length !== before) renderOutgoing(chat);
}

async function fetchUsage(chat) {
  if (!chat.id) return;
  try {
    const res = await api.usage(chat.id);
    if (state.active === chat) {
      chat.limits = res.limits || [];
      renderUsage(chat);
    }
  } catch {
    // ignore transient usage errors
  }
}

// --- Transcript Rendering (Incremental) ---

function isHiddenItem(item, showThoughts) {
  if (item.type === "message" && item.role === "thought" && !showThoughts) return true;
  if (item.type === "permission" && item.state === "waiting") return true;
  return false;
}

function buildDisplayEntries(items, fromIndex, coalesce, showThoughts) {
  const out = [];
  let i = fromIndex;
  while (i < items.length) {
    const item = items[i];
    if (coalesce && item.type === "call") {
      const calls = [item];
      let lastCall = i;
      let j = i + 1;
      while (j < items.length) {
        if (items[j].type === "call") {
          calls.push(items[j]);
          lastCall = j;
          j++;
        } else if (isHiddenItem(items[j], showThoughts)) {
          j++;
        } else {
          break;
        }
      }
      if (calls.length >= 2) {
        out.push({ type: "group", start: i, end: lastCall, calls });
        i = lastCall + 1;
        continue;
      }
    }
    out.push({ type: "item", start: i, end: i, item });
    i++;
  }
  return out;
}

function renderTranscript(forceAll) {
  const chat = state.active;
  if (!chat) return;
  const conv = chat.conv;
  const container = $("transcript-items");
  const showThoughts = Boolean(localStorage.getItem(THOUGHTS));
  const from = forceAll ? 0 : conv.takeChanged();
  if (forceAll) conv.takeChanged();

  let eFrom = 0;
  if (!forceAll && from > 0) {
    eFrom = chat.entries.findIndex((e) => e.end >= from);
    if (eFrom < 0) eFrom = chat.entries.length;
    if (conv.coalesce && eFrom > 0) {
      let back = eFrom - 1;
      while (back > 0 && chat.entries[back].type === "item" && isHiddenItem(chat.entries[back].item, showThoughts)) back--;
      const prev = chat.entries[back];
      if (prev && (prev.type === "group" || (prev.type === "item" && prev.item.type === "call"))) {
        eFrom = back;
      }
    }
  }
  const itemFrom = eFrom < chat.entries.length ? chat.entries[eFrom].start : chat.entries.length ? chat.entries[chat.entries.length - 1].end + 1 : 0;

  chat.entries.length = eFrom;
  while (container.children.length > eFrom) container.lastChild.remove();

  const added = buildDisplayEntries(conv.items, itemFrom, conv.coalesce, showThoughts);
  for (const entry of added) {
    const idx = chat.entries.length;
    chat.entries.push(entry);
    container.append(buildEntryNode(chat, idx, entry));
  }

  renderOutgoing(chat);

  const empty = $("transcript-empty");
  const hasAnything = conv.items.length > 0 || chat.outgoing.length > 0;
  empty.classList.toggle("hidden", hasAnything);
  if (!hasAnything) empty.textContent = chat.loading ? t("loading") : t("emptyPrompt");

  if (state.following) pin();
}

function renderAskPanel(chat) {
  const panel = $("ask-panel");
  const pending = chat.outgoing.length ? null : chat.conv.pendingQuestions;
  if (!pending || chat.ask.dismissedId === pending.id) {
    panel.classList.add("hidden");
    return;
  }
  if (chat.ask.id !== pending.id) {
    chat.ask = {
      id: pending.id,
      step: 0,
      answers: pending.questions.map(() => ({ selected: [], other: "" })),
      dismissedId: null,
    };
  }
  const total = pending.questions.length;
  const step = Math.min(chat.ask.step, total - 1);
  chat.ask.step = step;
  const q = pending.questions[step];
  const ans = chat.ask.answers[step] || (chat.ask.answers[step] = { selected: [], other: "" });

  panel.classList.remove("hidden");
  $("ask-progress").textContent = total > 1 ? t("questionOf", { current: step + 1, total }) : "";
  $("ask-question").textContent = clean(q.question);
  $("ask-hint").classList.toggle("hidden", !q.multiSelect);

  const opts = $("ask-options");
  opts.textContent = "";
  for (const opt of q.options) {
    const btn = document.createElement("button");
    btn.type = "button";
    const isSelected = ans.selected.includes(opt.label);
    btn.className = "ask-opt" + (isSelected ? " selected" : "");
    const label = document.createElement("span");
    label.textContent = clean(opt.label);
    btn.append(label);
    if (opt.description) {
      const desc = document.createElement("span");
      desc.className = "ask-opt-desc";
      desc.textContent = clean(opt.description);
      btn.append(desc);
    }
    btn.addEventListener("click", () => {
      if (q.multiSelect) {
        if (isSelected) ans.selected = ans.selected.filter((x) => x !== opt.label);
        else ans.selected = [...ans.selected, opt.label];
        renderAskPanel(chat);
      } else {
        ans.selected = [opt.label];
        ans.other = "";
        advanceAsk(chat, pending);
      }
    });
    opts.append(btn);
  }

  const otherInput = $("ask-other");
  if (otherInput.value !== ans.other) otherInput.value = ans.other;
  $("ask-back-btn").classList.toggle("hidden", step === 0);
  const nextBtn = $("ask-next-btn");
  const isLast = step === total - 1;
  nextBtn.textContent = isLast ? t("send") : t("questionNext");
  const hasAnswer = ans.selected.length > 0 || ans.other.trim().length > 0;
  nextBtn.disabled = !hasAnswer;
  if (state.following) pin();
}

function advanceAsk(chat, pending) {
  const step = chat.ask.step;
  const q = pending.questions[step];
  const ans = chat.ask.answers[step];
  const other = $("ask-other").value.trim();
  ans.other = other;
  if (!q.multiSelect && other) ans.selected = [];
  if (!ans.selected.length && !other) return;
  if (step < pending.questions.length - 1) {
    chat.ask.step = step + 1;
    renderAskPanel(chat);
    return;
  }
  const reply = pending.questions
    .map((item, idx) => {
      const a = chat.ask.answers[idx];
      const chosen = [...a.selected, ...(a.other.trim() ? [a.other.trim()] : [])];
      return `${clean(item.question)}\n${chosen.map((c) => `→ ${clean(c)}`).join("\n")}`;
    })
    .join("\n\n");
  chat.ask.dismissedId = pending.id;
  $("ask-panel").classList.add("hidden");
  sendText(chat, reply);
}

function renderOutgoing(chat) {
  const out = $("transcript-outgoing");
  out.textContent = "";
  for (const m of chat.outgoing) {
    const slot = document.createElement("div");
    slot.className = "item-slot";
    if (m.text.trim()) {
      const bubble = document.createElement("div");
      bubble.className = "msg-user sending";
      bubble.textContent = clean(m.text).replace(/^\n+|\n+$/g, "");
      slot.append(bubble);
    }
    if (m.attached.length) {
      const row = document.createElement("div");
      row.className = "pics-row mine sending";
      for (const att of m.attached) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "thumb-btn";
        const img = document.createElement("img");
        img.src = att.previewUrl;
        img.alt = t("attachedAlt");
        btn.append(img);
        row.append(btn);
      }
      slot.append(row);
    }
    const status = document.createElement("div");
    status.className = "msg-status sending";
    status.textContent = t("msgSending");
    slot.append(status);
    out.append(slot);
  }
}

function replaceEntry(chat, entryIndex, entry) {
  const container = $("transcript-items");
  if (container.children[entryIndex]) {
    container.replaceChild(buildEntryNode(chat, entryIndex, entry), container.children[entryIndex]);
  }
}

function buildCallBox(chat, item, onToggle) {
  const conv = chat.conv;
  const desc = conv.describeCall(item);
  const box = document.createElement("div");
  box.className = "call-box";
  const head = document.createElement("button");
  head.type = "button";
  head.className = `call-head ${desc.state}` + (desc.hasDetails ? " clickable" : "");
  const titleSpan = document.createElement("span");
  titleSpan.className = "call-title";
  const prefix = desc.hasDetails ? (desc.expanded ? "▾ " : "▸ ") : "";
  titleSpan.textContent = prefix + desc.title.slice(0, 300).replace(/\s*\n\s*/g, " ");
  head.append(titleSpan);
  if (desc.result) {
    const resSpan = document.createElement("span");
    resSpan.className = "call-result";
    resSpan.textContent = desc.result;
    head.append(resSpan);
  }
  if (desc.hasDetails) {
    head.addEventListener("click", () => {
      if (!conv.expanded.delete(item.id)) conv.expanded.add(item.id);
      onToggle();
    });
  }
  box.append(head);

  if (desc.expanded && desc.lines.length) {
    const pre = document.createElement("pre");
    pre.className = "call-lines";
    appendColoredLines(pre, desc.lines);
    box.append(pre);
    if (desc.hidden > 0) {
      const more = document.createElement("div");
      more.className = "call-more";
      more.textContent = tPlural("moreLines", desc.hidden);
      box.append(more);
    }
  }
  return box;
}

function buildEntryNode(chat, entryIndex, entry) {
  if (entry.type === "item") return buildItemNode(chat, entryIndex, entry.item);
  const conv = chat.conv;
  const desc = conv.describeGroup(entry.calls);
  const slot = document.createElement("div");
  slot.className = "item-slot";

  const group = document.createElement("div");
  group.className = "call-group";
  const head = document.createElement("button");
  head.type = "button";
  head.className = `call-head ${desc.state} clickable`;
  const titleSpan = document.createElement("span");
  titleSpan.className = "call-title";
  titleSpan.textContent = (desc.expanded ? "▾ " : "▸ ") + desc.title;
  head.append(titleSpan);
  if (desc.result) {
    const resSpan = document.createElement("span");
    resSpan.className = "call-result";
    resSpan.textContent = desc.result;
    head.append(resSpan);
  }
  head.addEventListener("click", () => {
    if (!conv.expandedGroups.delete(desc.key)) conv.expandedGroups.add(desc.key);
    replaceEntry(chat, entryIndex, entry);
  });
  group.append(head);

  if (desc.expanded) {
    const children = document.createElement("div");
    children.className = "call-group-children";
    for (const call of entry.calls) {
      children.append(buildCallBox(chat, call, () => replaceEntry(chat, entryIndex, entry)));
    }
    group.append(children);
  }
  slot.append(group);

  const pics = entry.calls.flatMap((c) => (c.status === "done" ? c.pictures : []));
  if (pics.length) slot.append(buildPicturesRow(chat.id, pics, false));
  return slot;
}

/** An item that shows nothing still has a node, so that they can be counted. */
function buildItemNode(chat, index, item) {
  const slot = fillItemNode(chat, index, item);
  slot.classList.toggle("hidden", !slot.childElementCount);
  return slot;
}

function fillItemNode(chat, index, item) {
  const slot = document.createElement("div");
  slot.className = "item-slot";
  const conv = chat.conv;

  if (item.type === "message") {
    if (item.role === "user") {
      const text = clean(item.text).replace(/^\n+|\n+$/g, "");
      if (text) {
        const bubble = document.createElement("div");
        bubble.className = "msg-user";
        bubble.textContent = text;
        slot.append(bubble);
      }
      if (item.pictures.length) slot.append(buildPicturesRow(chat.id, item.pictures, true));
      const status = conv.messageStatus(item);
      if (status && (text || item.pictures.length)) {
        const badge = document.createElement("div");
        badge.className = `msg-status ${status}`;
        badge.textContent = status === "pending" ? t("msgPending") : t("msgProcessed");
        slot.append(badge);
      }
    } else {
      const thought = item.role === "thought";
      if (thought && !localStorage.getItem(THOUGHTS)) return slot;
      const seen = new Set();
      for (const block of conv.getBlocks(item)) {
        slot.append(renderBlock(block, thought, copyText, t("copy")));
        const linked = thought ? [] : linkedPictures([block], item.messageId).filter((p) => !seen.has(p.path) && seen.add(p.path));
        if (linked.length) slot.append(buildPicturesRow(chat.id, linked, false));
      }
      if (item.pictures.length) slot.append(buildPicturesRow(chat.id, item.pictures, false));
    }
    return slot;
  }

  if (item.type === "call") {
    slot.append(buildCallBox(chat, item, () => replaceEntry(chat, index, chat.entries[index])));
    if (item.status === "done" && item.pictures.length) {
      slot.append(buildPicturesRow(chat.id, item.pictures, false));
    }
    return slot;
  }

  if (item.type === "permission") {
    if (item.state === "waiting") return slot;
    const title = conv.callTitle(item.call);
    const note = document.createElement("div");
    if (item.state === "cancelled") {
      note.className = "note-row refused";
      note.textContent = t("notAnswered", { title });
    } else {
      const allows = item.answer?.allows !== false;
      note.className = `note-row ${allows ? "allowed" : "refused"}`;
      const prefix = item.answer ? `${clean(item.answer.name)}: ` : "";
      note.textContent = prefix + title;
    }
    slot.append(note);
    return slot;
  }

  if (item.type === "ending") {
    const note = document.createElement("div");
    if (item.reason === "cancelled") {
      note.className = "note-row stopped";
      note.textContent = t("stopped");
    } else if (item.reason === "interrupted") {
      note.className = "note-row stopped";
      note.textContent = t("interrupted");
    } else {
      note.className = "note-row error";
      note.textContent = clean(t("agentStopped", { reason: item.error || item.reason.replace(/_/g, " ") }));
    }
    slot.append(note);
    return slot;
  }

  return slot;
}

function appendColoredLines(pre, lines) {
  lines.forEach((line, i) => {
    const span = document.createElement("span");
    span.className = `line-${line.kind}`;
    span.textContent = line.text + (i < lines.length - 1 ? "\n" : "");
    pre.append(span);
  });
}

async function showPicture(img, sessionId, pic, height) {
  const url = await api.picture(sessionId, pic, height);
  img.src = url;
  try {
    await img.decode();
  } finally {
    URL.revokeObjectURL(url);
  }
}

const waiting = new WeakMap();
const visible = new IntersectionObserver((entries) => {
  for (const entry of entries) {
    if (!entry.isIntersecting) continue;
    visible.unobserve(entry.target);
    waiting.get(entry.target)?.();
  }
}, { rootMargin: "600px" });

function onceVisible(el, action) {
  waiting.set(el, action);
  visible.observe(el);
}

function buildPicturesRow(sessionId, pictures, mine) {
  const row = document.createElement("div");
  row.className = "pics-row" + (mine ? " mine" : "");
  for (const pic of pictures) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "thumb-btn";
    const name = pic.path ? clean(pic.path.replace(/\/+$/, "").split("/").pop()) : t("picture");
    if (!sessionId) {
      const miss = document.createElement("span");
      miss.className = "thumb-missing";
      miss.textContent = name;
      btn.append(miss);
    } else {
      const img = document.createElement("img");
      img.alt = name;
      onceVisible(btn, () => showPicture(img, sessionId, pic, 400).catch(() => {
        btn.textContent = "";
        const miss = document.createElement("span");
        miss.className = "thumb-missing";
        miss.textContent = t("pictureNotAvailable", { name });
        btn.append(miss);
      }));
      btn.append(img);
      btn.addEventListener("click", () => openLightbox(sessionId, pic, name));
    }
    row.append(btn);
  }
  return row;
}

// Where we last scrolled to. Scroll events come late, when there can be more below already: that is not the user's doing.
let pinned = { top: 0, height: 0 };

function pin() {
  const el = $("transcript");
  el.scrollTop = el.scrollHeight;
  pinned = { top: el.scrollTop, height: el.scrollHeight };
}

function onScroll() {
  const el = $("transcript");
  if (el.scrollHeight - el.scrollTop - el.clientHeight < 40) state.following = true;
  // Up, and not because there is less to show.
  else if (el.scrollTop < pinned.top && el.scrollHeight >= pinned.height) state.following = false;
}

function scrollToBottom() {
  requestAnimationFrame(() => {
    if (state.following) pin();
  });
}

// --- Chat Status, Usage, Plan, Permissions, Attached ---

function currentModelLabel(chat) {
  const listed = state.sessions.find((s) => s.sessionId === chat.id);
  const model = chat.conv.model || listed?._meta?.model;
  const thinking = chat.conv.thinking || listed?._meta?.thinking;
  return [model, thinking].filter(Boolean).map(clean).join(" · ");
}

function renderChatStatus() {
  const chat = state.active;
  if (!chat) return;
  const conv = chat.conv;
  const question = conv.waiting && conv.waiting.requestId !== chat.answered ? conv.waiting : null;

  $("chat-title").textContent = clean(conv.title || "") || (chat.id ? t("untitled") : t("chatNew"));

  const listed = state.sessions.find((s) => s.sessionId === chat.id);
  const agent = listed?._meta?.agent || chat.agent;
  const place = listed ? sessionPlace(listed) : clean((chat.cwd || "").replace(/\/+$/, "").split("/").pop() || chat.cwd || "");
  let status = null;
  if (!state.online) status = t("cannotReach");
  else if (agentStarting(agent)) status = agentStarting(agent);
  else if (question) status = t("subtitleAsking");
  else if (conv.running) status = t("subtitleWorking");
  const shellsText = conv.backgroundShells > 0 ? tPlural("shellsRunning", conv.backgroundShells) : null;
  const subtitleEl = $("chat-subtitle");
  subtitleEl.textContent = [place, status, shellsText].filter(Boolean).join(" · ");
  subtitleEl.title = chat.cwd || "";
  $("syncing").classList.toggle("hidden", !(conv.updating && conv.items.length));

  $("settings-btn").classList.toggle("hidden", conv.terminal);
  $("terminal-bar").classList.toggle("hidden", !conv.terminal);
  $("composer").classList.toggle("hidden", conv.terminal);
  $("stop-btn").classList.toggle("hidden", !conv.running);

  const errBar = $("error-bar");
  errBar.classList.toggle("hidden", !chat.error);
  if (chat.error) errBar.textContent = clean(chat.error);

  const planBar = $("plan-bar");
  const steps = conv.running ? conv.plan : [];
  const activeStep = steps.find((s) => s.status === "running") || steps.find((s) => s.status === "waiting");
  if (activeStep) {
    planBar.textContent = t("planStep", { current: steps.indexOf(activeStep) + 1, total: steps.length, title: clean(activeStep.title) });
    planBar.classList.remove("hidden");
  } else {
    planBar.classList.add("hidden");
  }

  $("working-indicator").classList.toggle("hidden", !(conv.running && !question));
  renderUsage(chat);
  renderQuestion(chat, question);
  renderAskPanel(chat);
  renderAttached(chat);
  if ($("settings-dialog").open) renderSettingsDialog();
}

function setMeter(elId, pct) {
  const el = $(elId);
  const fill = el.querySelector(".meter-fill");
  const pctEl = el.querySelector(".meter-pct");
  el.classList.remove("high", "critical");
  if (pct == null) {
    fill.style.width = "0%";
    pctEl.textContent = "—";
    return;
  }
  const clamped = Math.max(0, Math.min(100, pct));
  fill.style.width = `${clamped}%`;
  pctEl.textContent = `${clamped}%`;
  if (clamped >= 95) el.classList.add("critical");
  else if (clamped >= 80) el.classList.add("high");
}

function contextPercent(ctx) {
  if (!ctx || !ctx.size) return null;
  if (ctx.used === 0) return 0;
  return Math.max(1, Math.round((ctx.used * 100) / ctx.size));
}

function renderUsage(chat) {
  const bar = $("usage-bar");
  bar.classList.toggle("hidden", !chat.id);
  if (!chat.id) return;
  $("usage-model").textContent = currentModelLabel(chat);
  setMeter("meter-context", contextPercent(chat.conv.context));
  const sess = chat.limits.find((l) => l.kind === "session");
  const week = chat.limits.find((l) => l.kind === "week");
  setMeter("meter-session", sess ? 100 - sess.remaining : null);
  setMeter("meter-week", week ? 100 - week.remaining : null);
}

function renderQuestion(chat, question) {
  const panel = $("question-panel");
  const nextId = question ? question.requestId : null;
  if (chat.askedId === nextId) return;
  chat.askedId = nextId;
  panel.classList.toggle("hidden", !question);
  if (!question) return;

  const desc = chat.conv.describeQuestion(question);
  $("question-title").textContent = desc.title;
  const cmdEl = $("question-command");
  cmdEl.classList.toggle("hidden", !desc.command);
  if (desc.command) cmdEl.textContent = desc.command;

  const linesEl = $("question-lines");
  linesEl.textContent = "";
  linesEl.classList.toggle("hidden", !desc.lines.length);
  if (desc.lines.length) appendColoredLines(linesEl, desc.lines);

  const opts = $("question-options");
  opts.textContent = "";
  for (const opt of question.options) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "opt-btn" + (opt.allows === true ? " allow" : opt.allows === false ? " reject" : "");
    btn.textContent = clean(opt.name);
    btn.addEventListener("click", () => answerPermission(chat, question, opt));
    opts.append(btn);
  }
  if (state.following) pin();
}

async function answerPermission(chat, question, option) {
  chat.answered = question.requestId;
  renderChatStatus();
  try {
    await api.answerPermission(chat.id, question.requestId, option.id);
  } catch (err) {
    if (err.code !== -32002) {
      chat.answered = null;
      chat.error = err.message;
      renderChatStatus();
    }
  }
}

function renderAttached(chat) {
  const strip = $("attached-strip");
  const items = chat.conv.terminal ? [] : chat.attached;
  strip.classList.toggle("hidden", !items.length);
  strip.textContent = "";
  for (const att of items) {
    const box = document.createElement("div");
    box.className = "attached-item";
    const img = document.createElement("img");
    img.src = att.previewUrl;
    img.alt = t("attachedAlt");
    const rm = document.createElement("button");
    rm.type = "button";
    rm.className = "attached-remove";
    rm.title = t("removePicture");
    rm.textContent = "×";
    rm.addEventListener("click", () => {
      chat.attached = chat.attached.filter((a) => a !== att);
      renderAttached(chat);
    });
    box.append(img, rm);
    strip.append(box);
  }
}

// --- Sending, Steering, Picture Attachment ---

async function encodeImageFile(file) {
  const bmp = await createImageBitmap(file, { imageOrientation: "from-image" });
  try {
    const longest = Math.max(bmp.width, bmp.height);
    const scale = longest > MAX_SENT_PX ? MAX_SENT_PX / longest : 1;
    const w = Math.max(1, Math.round(bmp.width * scale));
    const h = Math.max(1, Math.round(bmp.height * scale));
    const canvas = document.createElement("canvas");
    canvas.width = w;
    canvas.height = h;
    const ctx = canvas.getContext("2d");
    ctx.fillStyle = "#ffffff";
    ctx.fillRect(0, 0, w, h);
    ctx.drawImage(bmp, 0, 0, w, h);
    const dataUrl = canvas.toDataURL("image/jpeg", 0.9);
    const base64 = dataUrl.slice(dataUrl.indexOf(",") + 1);
    return { mimeType: "image/jpeg", data: base64, previewUrl: dataUrl };
  } finally {
    bmp.close();
  }
}

async function attachFiles(files) {
  const chat = state.active;
  if (!chat || chat.conv.terminal) return;
  for (const file of files) {
    if (!file.type.startsWith("image/")) continue;
    if (chat.attached.length >= MAX_ATTACHED) break;
    try {
      const encoded = await encodeImageFile(file);
      if (!chat.attached.some((a) => a.data === encoded.data)) {
        chat.attached.push(encoded);
        renderAttached(chat);
      }
    } catch {
      toast(t("pictureCannotRead"));
    }
  }
}

/** Again and again while yondd cannot be reached. It ignores a message that it has already. */
async function deliver(id, blocks, outgoing) {
  for (;;) {
    try {
      return await api.prompt(id, blocks, outgoing.id, outgoing.abort.signal);
    } catch (err) {
      if (err instanceof ApiError || outgoing.abort.signal.aborted) throw err;
      outgoing.stuck = true;
      await new Promise((resolve) => setTimeout(resolve, RESEND_MS));
      if (outgoing.abort.signal.aborted) throw err;
    }
  }
}

async function sendMessage() {
  const chat = state.active;
  if (!chat || chat.conv.terminal) return;
  const input = $("message-input");
  const text = input.value;
  if (!text.trim() && !chat.attached.length) return;
  const attached = chat.attached;
  chat.attached = [];
  setInput(chat, "");
  await sendText(chat, text, attached);
}

async function sendText(chat, text, attached = []) {
  if (!chat || chat.conv.terminal) return;
  if (!text.trim() && !attached.length) return;

  chat.error = null;
  state.following = true;

  const outgoing = { id: genId(), text: text.replace(/^\n+|\n+$/g, ""), attached, abort: new AbortController() };
  chat.outgoing.push(outgoing);
  renderAttached(chat);
  renderOutgoing(chat);
  renderChatStatus();
  scrollToBottom();

  const promptBlocks = [];
  if (outgoing.text || !attached.length) promptBlocks.push({ type: "text", text: outgoing.text });
  for (const att of attached) promptBlocks.push({ type: "image", mimeType: att.mimeType, data: att.data });

  try {
    const id = await ensureSession(chat);
    await deliver(id, promptBlocks, outgoing);
    if (state.active === chat) {
      chat.outgoing = chat.outgoing.filter((m) => m !== outgoing);
      renderOutgoing(chat);
    }
  } catch (err) {
    if (outgoing.abort.signal.aborted) return; // it has arrived
    const input = $("message-input");
    const unsent = [outgoing.text, state.active === chat ? input.value : draftOf(chat)].filter((s) => s.trim()).join("\n\n");
    if (state.active !== chat) saveDraft(chat, unsent);
    if (state.active === chat) {
      chat.outgoing = chat.outgoing.filter((m) => m !== outgoing);
      setInput(chat, unsent);
      chat.attached = [...attached, ...chat.attached].slice(0, MAX_ATTACHED);
      chat.error = t("notSent", { error: err.message });
      renderOutgoing(chat);
      renderAttached(chat);
      renderChatStatus();
    }
  }
}

function autoSizeInput() {
  const el = $("message-input");
  el.style.height = "auto"; // the scrollHeight is without the border
  el.style.height = `${Math.min(el.scrollHeight + 2, 180)}px`;
}

// --- Modals: New Conversation, Settings, Usage, Delete, Lightbox ---

async function openNewDialog() {
  const dlg = $("new-dialog");
  const agents = state.info?.agents || [];
  const agentSec = $("new-agent-section");
  const agentGroup = $("new-agents");
  agentGroup.textContent = "";

  if (agents.length > 1) {
    agentSec.classList.remove("hidden");
    const lastAgent = state.sessions[0]?._meta?.agent;
    const defaultIdx = Math.max(0, agents.findIndex((a) => a.name === lastAgent));
    agents.forEach((agent, i) => {
      const lbl = document.createElement("label");
      lbl.className = "radio-chip";
      const radio = document.createElement("input");
      radio.type = "radio";
      radio.name = "new-agent";
      radio.value = agent.id;
      if (i === defaultIdx) radio.checked = true;
      lbl.append(radio, document.createTextNode(clean(agent.name)));
      agentGroup.append(lbl);
    });
  } else {
    agentSec.classList.add("hidden");
  }

  const used = state.sessions.map((s) => ({ cwd: s.cwd, folder: s._meta?.folder ?? s.cwd }));
  let remote = [];
  try {
    remote = (await api.folders()).folders || [];
  } catch {
    remote = [];
  }
  const seen = new Set();
  const folders = [];
  for (const f of [...used, ...remote]) {
    if (f.cwd && !seen.has(f.cwd)) {
      seen.add(f.cwd);
      folders.push(f);
    }
  }

  const list = $("folder-list");
  list.textContent = "";
  const chosenAgent = () => dlg.querySelector('input[name="new-agent"]:checked')?.value || null;
  for (const f of folders) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "folder-item";
    btn.textContent = folderPlace(f);
    btn.title = f.cwd;
    btn.addEventListener("click", () => {
      dlg.close();
      openConversation(null, f.cwd, chosenAgent());
    });
    list.append(btn);
  }
  list.parentElement.classList.toggle("hidden", !folders.length);
  $("folder-input").value = folders[0]?.folder || "";
  dlg.showModal();
  if (!folders.length) $("folder-input").focus();
}

async function openSettingsDialog() {
  const chat = state.active;
  if (!chat || chat.conv.terminal) return;
  const dlg = $("settings-dialog");
  chat.error = null;
  chat.settings = null;
  $("setting-thoughts").checked = Boolean(localStorage.getItem(THOUGHTS));
  dlg.showModal();
  renderSettingsDialog();
  try {
    const id = await ensureSession(chat);
    const res = await api.options(id);
    if (state.active === chat) {
      chat.settings = res.configOptions || [];
      renderSettingsDialog();
    }
  } catch (err) {
    if (state.active === chat) {
      chat.error = err.message;
      renderSettingsDialog();
    }
  }
}

function renderSettingsDialog() {
  const chat = state.active;
  if (!chat) return;
  const opts = chat.settings || [];
  const enabled = !chat.choosing && !chat.conv.terminal && chat.settings != null;

  const fillSelect = (rowId, selId, category) => {
    const opt = opts.find((o) => o.category === category && o.options?.length);
    const row = $(rowId);
    row.classList.toggle("hidden", !opt);
    if (!opt) return;
    const sel = $(selId);
    sel.dataset.configId = opt.id;
    sel.textContent = "";
    for (const c of opt.options) {
      const o = document.createElement("option");
      o.value = c.value;
      o.textContent = clean(c.name || c.value);
      if (c.value === opt.currentValue) o.selected = true;
      sel.append(o);
    }
    sel.disabled = !enabled;
  };

  fillSelect("setting-model-row", "setting-model", "model");
  fillSelect("setting-thinking-row", "setting-thinking", "thought_level");

  const mode = opts.find((o) => o.category === "mode");
  const acceptChoice = mode?.options?.find((c) => ACCEPT_MODES.has(c.value))?.value || null;
  const acceptAll = opts.find((o) => o.id === ACCEPT_ALL_ID);
  const allOn = acceptAll?.currentValue === "on";

  $("setting-accept-row").classList.toggle("hidden", !acceptChoice);
  const acceptBox = $("setting-accept");
  acceptBox.dataset.configId = mode?.id || "";
  acceptBox.dataset.acceptValue = acceptChoice || "";
  acceptBox.checked = Boolean((acceptChoice && mode.currentValue === acceptChoice) || allOn);
  acceptBox.disabled = !enabled || allOn;

  $("setting-accept-all-row").classList.toggle("hidden", !acceptAll);
  const allBox = $("setting-accept-all");
  allBox.checked = allOn;
  allBox.disabled = !enabled;

  const coalesceOpt = opts.find((o) => o.id === COALESCE_ID);
  $("setting-coalesce-row").classList.toggle("hidden", !coalesceOpt);
  const coalesceBox = $("setting-coalesce");
  coalesceBox.checked = coalesceOpt ? coalesceOpt.currentValue !== "off" : chat.conv.coalesce;
  coalesceBox.disabled = !enabled;

  const note = $("setting-note");
  note.classList.toggle("hidden", !acceptChoice && !acceptAll);
  note.classList.toggle("warn", allOn);
  note.textContent = allOn ? t("acceptAllNote") : t("acceptNote");

  const status = $("setting-status");
  const text = chat.error ? clean(chat.error) : chat.settings == null ? t("loading") : "";
  status.classList.toggle("hidden", !text);
  status.textContent = text;
  renderLanguageSelect();
}

function renderLanguageSelect() {
  const sel = $("setting-language");
  if (!sel) return;
  const pref = getPreference();
  sel.textContent = "";
  for (const lang of LANGUAGES) {
    const o = document.createElement("option");
    o.value = lang.code;
    o.textContent = lang.native || t(lang.labelKey);
    if (lang.code === pref) o.selected = true;
    sel.append(o);
  }
}

async function chooseOption(configId, value) {
  const chat = state.active;
  if (!chat || !configId) return;
  chat.choosing = true;
  chat.error = null;
  renderSettingsDialog();
  try {
    const id = await ensureSession(chat);
    const res = await api.setOption(id, configId, value);
    if (state.active === chat) {
      chat.settings = res.configOptions || [];
      fetchUsage(chat);
    }
  } catch (err) {
    if (state.active === chat) chat.error = err.message;
  } finally {
    if (state.active === chat) {
      chat.choosing = false;
      renderSettingsDialog();
      renderChatStatus();
    }
  }
}

function openUsageDialog() {
  const chat = state.active;
  if (!chat || !chat.id) return;
  const locale = getLanguage();
  const ctx = chat.conv.context;
  const ctxLine = ctx
    ? t("usageContextDetail", { pct: contextPercent(ctx), used: ctx.used.toLocaleString(locale), size: ctx.size.toLocaleString(locale) })
    : t("usageUnknown", { label: t("usageContext") });

  const describeLimit = (label, kind) => {
    const lim = chat.limits.find((l) => l.kind === kind);
    if (!lim) return t("usageUnknown", { label });
    const used = t("usageUsed", { label, pct: 100 - lim.remaining });
    if (!lim.resetsAt) return used;
    const d = new Date(lim.resetsAt);
    return Number.isNaN(d.getTime()) ? used : `${used}\n${t("usageResets", { when: d.toLocaleString(locale) })}`;
  };

  $("usage-dialog-title").textContent = currentModelLabel(chat) || t("usageTitle");
  $("usage-dialog-body").textContent = [
    ctxLine,
    describeLimit(t("usageSessionLong"), "session"),
    describeLimit(t("usageWeekLong"), "week"),
  ].join("\n\n");
  $("usage-dialog").showModal();
}

function openRenameDialog(target) {
  if (!target) return;
  const current = "sessionId" in target ? target.title : target.conv.title;
  state.pendingRename = target;
  const input = $("rename-input");
  input.value = clean(current || "").replace(/\n/g, " ").trim();
  $("rename-dialog").showModal();
  input.focus();
  input.select();
}

function confirmDelete(session) {
  state.pendingDelete = session;
  $("delete-dialog-title").textContent = t("deleteDialogConfirmTitle", { name: clean(session.title || "") || sessionPlace(session) });
  $("delete-dialog").showModal();
}

function openLightbox(sessionId, pic, name) {
  const img = $("lightbox-img");
  img.classList.remove("zoomed");
  img.removeAttribute("src");
  img.alt = name;
  showPicture(img, sessionId, pic, null).catch((err) => toast(err.message || t("pictureCannotShow")));
  $("lightbox-caption").textContent = pic.path ? name : "";
  $("picture-dialog").showModal();
}

// --- Event Wiring & Boot ---

function wireEvents() {
  document.querySelectorAll("[data-close]").forEach((btn) => {
    btn.addEventListener("click", () => btn.closest("dialog")?.close());
  });
  document.querySelectorAll("dialog").forEach((dlg) => {
    dlg.addEventListener("click", (ev) => {
      if (ev.target === dlg) dlg.close();
    });
  });

  $("refresh-sessions-btn").addEventListener("click", refreshSessions);
  $("new-session-btn").addEventListener("click", openNewDialog);
  $("back-btn").addEventListener("click", () => $("app").classList.remove("in-chat"));
  $("chat-title").addEventListener("click", () => openRenameDialog(state.active));
  $("rename-btn").addEventListener("click", () => openRenameDialog(state.active));
  $("settings-btn").addEventListener("click", openSettingsDialog);
  $("usage-bar").addEventListener("click", openUsageDialog);
  $("usage-bar").addEventListener("keydown", (ev) => {
    if (ev.key === "Enter" || ev.key === " ") openUsageDialog();
  });

  $("error-bar").addEventListener("click", () => {
    if (state.active) {
      state.active.error = null;
      renderChatStatus();
    }
  });

  $("send-btn").addEventListener("click", sendMessage);
  $("ask-dismiss-btn").addEventListener("click", () => {
    if (!state.active) return;
    const pending = state.active.conv.pendingQuestions;
    if (pending) state.active.ask.dismissedId = pending.id;
    renderAskPanel(state.active);
  });
  $("ask-back-btn").addEventListener("click", () => {
    const chat = state.active;
    if (!chat || chat.ask.step <= 0) return;
    chat.ask.answers[chat.ask.step].other = $("ask-other").value;
    chat.ask.step -= 1;
    renderAskPanel(chat);
  });
  $("ask-next-btn").addEventListener("click", () => {
    const chat = state.active;
    const pending = chat?.conv.pendingQuestions;
    if (chat && pending) advanceAsk(chat, pending);
  });
  $("ask-other").addEventListener("input", () => {
    const chat = state.active;
    if (!chat || !chat.ask.answers[chat.ask.step]) return;
    chat.ask.answers[chat.ask.step].other = $("ask-other").value;
    const ans = chat.ask.answers[chat.ask.step];
    $("ask-next-btn").disabled = !ans.selected.length && !ans.other.trim().length;
  });
  $("ask-other").addEventListener("keydown", (ev) => {
    if (ev.key === "Enter" && !ev.isComposing) {
      ev.preventDefault();
      const chat = state.active;
      const pending = chat?.conv.pendingQuestions;
      if (chat && pending) advanceAsk(chat, pending);
    }
  });
  $("stop-btn").addEventListener("click", async () => {
    if (!state.active?.id) return;
    try {
      await api.cancel(state.active.id);
    } catch (err) {
      state.active.error = err.message;
      renderChatStatus();
    }
  });
  $("terminal-refresh-btn").addEventListener("click", async () => {
    if (!state.active?.id) return;
    state.following = true;
    try {
      await api.refresh(state.active.id);
    } catch (err) {
      state.active.error = err.message;
      renderChatStatus();
    }
  });

  window.addEventListener("pagehide", () => {
    const chat = state.active;
    const stuck = (chat?.outgoing || []).filter((m) => m.stuck).map((m) => m.text);
    if (stuck.length) saveDraft(chat, [...stuck, $("message-input").value].filter((s) => s.trim()).join("\n\n"));
  });

  const input = $("message-input");
  input.addEventListener("input", () => {
    autoSizeInput();
    if (state.active) saveDraft(state.active, input.value);
  });
  input.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter" && !ev.shiftKey && !ev.isComposing) {
      ev.preventDefault();
      sendMessage();
    }
  });
  input.addEventListener("paste", (ev) => {
    const files = [...(ev.clipboardData?.files || [])].filter((f) => f.type.startsWith("image/"));
    if (files.length) {
      ev.preventDefault();
      attachFiles(files);
    }
  });

  const composer = $("composer");
  composer.addEventListener("dragover", (ev) => {
    ev.preventDefault();
    composer.classList.add("drag-over");
  });
  composer.addEventListener("dragleave", () => composer.classList.remove("drag-over"));
  composer.addEventListener("drop", (ev) => {
    ev.preventDefault();
    composer.classList.remove("drag-over");
    if (ev.dataTransfer?.files?.length) attachFiles([...ev.dataTransfer.files]);
  });

  $("attach-btn").addEventListener("click", () => $("file-input").click());
  $("file-input").addEventListener("change", (ev) => {
    const files = [...(ev.target.files || [])];
    ev.target.value = "";
    if (files.length) attachFiles(files);
  });

  $("transcript").addEventListener("scroll", onScroll);
  const resized = new ResizeObserver(() => state.following && pin()); // also when a picture or a question appears
  for (const id of ["transcript", "transcript-items", "transcript-outgoing"]) resized.observe($(id));

  $("new-dialog").querySelector("form").addEventListener("submit", (ev) => {
    ev.preventDefault();
    const cwd = $("folder-input").value.trim();
    if (!cwd) return;
    const agent = $("new-dialog").querySelector('input[name="new-agent"]:checked')?.value || null;
    $("new-dialog").close();
    openConversation(null, cwd, agent);
  });

  $("setting-model").addEventListener("change", (ev) => chooseOption(ev.target.dataset.configId, ev.target.value));
  $("setting-thinking").addEventListener("change", (ev) => chooseOption(ev.target.dataset.configId, ev.target.value));
  $("setting-accept").addEventListener("change", (ev) => {
    const val = ev.target.checked ? ev.target.dataset.acceptValue : "default";
    chooseOption(ev.target.dataset.configId, val);
  });
  $("setting-thoughts").addEventListener("change", (ev) => {
    if (ev.target.checked) localStorage.setItem(THOUGHTS, "1");
    else localStorage.removeItem(THOUGHTS);
    renderTranscript(true);
  });
  $("setting-accept-all").addEventListener("change", (ev) => chooseOption(ACCEPT_ALL_ID, ev.target.checked ? "on" : "off"));
  $("setting-coalesce").addEventListener("change", (ev) => chooseOption(COALESCE_ID, ev.target.checked ? "on" : "off"));
  $("setting-language").addEventListener("change", (ev) => {
    setLanguage(ev.target.value);
    applyI18n();
    updateServerStatus();
    renderSessions();
    if (state.active) {
      renderTranscript(true);
      renderChatStatus();
    } else {
      renderLanguageSelect();
    }
  });

  $("rename-dialog").querySelector("form").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const target = state.pendingRename;
    const title = $("rename-input").value.trim();
    if (!target || !title) return;
    $("rename-dialog").close();
    try {
      const id = "sessionId" in target ? target.sessionId : await ensureSession(target);
      const res = await api.renameSession(id, title);
      if (res.session) {
        upsertSession(res.session);
        if (state.active?.id === id) {
          state.active.conv.applySession(res.session);
          renderChatStatus();
        }
      }
    } catch (err) {
      toast(err.message || t("couldNotRename"));
    }
  });

  $("delete-confirm-btn").addEventListener("click", async () => {
    const target = state.pendingDelete;
    $("delete-dialog").close();
    if (!target) return;
    try {
      await api.deleteSession(target.sessionId);
      removeSession(target.sessionId);
    } catch (err) {
      toast(err.message || t("couldNotDelete"));
    }
  });

  $("lightbox-img").addEventListener("click", (ev) => ev.target.classList.toggle("zoomed"));
}

function showSignIn(message) {
  $("sign-in-error").textContent = message || "";
  $("app").classList.add("hidden");
  $("sign-in").classList.remove("hidden");
}

async function boot() {
  applyI18n();
  onSignedOut(() => showSignIn());
  window.addEventListener("hashchange", () => {
    if (location.hash.startsWith("#code=")) location.reload(); // such a link, opened in this tab
  });
  if (location.hash.startsWith("#code=")) {
    const code = location.hash.slice(6);
    history.replaceState(null, "", "/");
    try {
      await signIn(code);
    } catch (err) {
      return showSignIn(err.message);
    }
  }
  wireEvents();
  try {
    state.info = await api.info();
  } catch (err) {
    if (err.status === 401) return;
    state.info = null;
  }
  updateServerStatus();

  const openFromHash = () => {
    const fresh = /^#\/new\/([^/]+)\/([^/]*)$/.exec(location.hash);
    if (fresh) {
      const [cwd, agent] = fresh.slice(1).map(decodeURIComponent);
      return openConversation(null, cwd, agent || null);
    }
    const m = /^#\/session\/(.+)$/.exec(location.hash);
    if (!m) {
      if (state.active) closeActive();
      return;
    }
    const id = decodeURIComponent(m[1]);
    if (state.active?.id === id) return;
    const found = state.sessions.find((s) => s.sessionId === id);
    if (found) openExisting(found);
  };
  window.addEventListener("hashchange", openFromHash);

  state.sessionsStream = api.streamSessions({
    async onOpen() {
      state.online = true;
      if (!state.info) state.info = await api.info().catch(() => null);
      if (state.active && !state.active.id && !state.active.creating) {
        ensureSession(state.active).catch((err) => {
          if (state.active) {
            state.active.error = err.message;
            renderChatStatus();
          }
        });
      }
      updateServerStatus();
      renderChatStatus();
    },
    onError() {
      state.online = false;
      updateServerStatus();
      renderChatStatus();
    },
    sessions(data) {
      state.online = true;
      state.sessions = data.sessions || [];
      state.sessionsLoaded = true;
      if (state.info && data.agent) state.info.agent = data.agent;
      updateServerStatus();
      renderSessions();
      if (!state.active) openFromHash();
    },
    changed(data) {
      if (data.session) upsertSession(data.session);
    },
    deleted(data) {
      if (data.sessionId) removeSession(data.sessionId);
    },
    agent(agentState) {
      if (state.info) state.info.agent = agentState;
      updateServerStatus();
      renderChatStatus();
    },
  });

  setInterval(renderSessions, 60_000);
}

boot();
