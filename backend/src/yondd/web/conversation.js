// Conversation state reducer ported from core/Conversation.kt + app/Transcript.kt.

import { computeDiff, formatDiffLines } from "./diff.js";
import { t, tPlural } from "./i18n.js";
import { clean, isPicturePath, parseMarkdown } from "./markdown.js";

const FENCED_RE = /^(`{3,})[a-z]*\n(?:Exit code (\d+)(?:\n|(?=\n`)))?([\s\S]*?)\n?\1\s*$/;
const MAX_CALL_LINES = 500;
const SHORT_TITLE = 30;
const MAX_LINE_WIDTH = 1000;

function pictureOf(content) {
  if (content && content.type === "image" && content._meta?.blob) {
    return { blob: content._meta.blob };
  }
  return null;
}

function parseQuestions(questions) {
  if (!Array.isArray(questions) || !questions.length) return [];
  const parsed = [];
  for (const q of questions) {
    if (!q || typeof q !== "object") continue;
    const question = typeof q.question === "string" ? q.question.trim() : "";
    const options = Array.isArray(q.options)
      ? q.options
          .map((opt) => {
            if (typeof opt === "string") return opt.trim() ? { label: opt.trim(), description: null } : null;
            if (opt && typeof opt === "object") {
              const label = (typeof opt.label === "string" ? opt.label : typeof opt.name === "string" ? opt.name : "").trim();
              const description = typeof opt.description === "string" && opt.description.trim() ? opt.description.trim() : null;
              return label ? { label, description } : null;
            }
            return null;
          })
          .filter(Boolean)
      : [];
    if (question || options.length) {
      parsed.push({ question, options, multiSelect: Boolean(q.is_multi_select || q.multiSelect) });
    }
  }
  return parsed;
}

function formatQuestions(parsed) {
  if (!parsed.length) return null;
  return parsed
    .map((q) => {
      const opts = q.options.map((opt, idx) => `${idx + 1}. ${opt.label}${opt.description ? ` — ${opt.description}` : ""}`);
      return [q.question, ...opts].filter(Boolean).join("\n");
    })
    .join("\n\n");
}

function parseSteps(entries, titleKey) {
  return (entries || []).map((e) => {
    const raw = e?.status;
    const status = raw === "done" || raw === "completed" ? "done" : raw === "in_progress" ? "running" : "waiting";
    return { title: String(e?.[titleKey] || ""), status };
  });
}

export class Conversation {
  constructor(cwd = null) {
    this.cwd = cwd;
    this.items = [];
    this._calls = new Map();
    this._messageIds = new Set();
    this._openTurns = [];
    this._summary = null;
    this.plan = [];
    this.title = null;
    this.context = null;
    this.model = null;
    this.thinking = null;
    this.terminal = false;
    this.backgroundShells = 0;
    this.updating = false; // yondd is reading what has been said elsewhere
    this.coalesce = true;
    this.running = false;
    this.lastSeq = 0;
    this.complete = false;
    this.expanded = new Set(); // ids of calls
    this.expandedGroups = new Set(); // id of the first call in an expanded group
    this._touched = 0;
  }

  _touch(index) {
    if (index >= 0 && index < this._touched) this._touched = index;
  }

  takeChanged() {
    const at = Math.min(this._touched, this.items.length);
    this._touched = this.items.length;
    return at;
  }

  get waiting() {
    for (const item of this.items) {
      if (item.type === "permission" && item.state === "waiting") return item;
    }
    return null;
  }

  /** Unanswered ask_question / AskUserQuestion tool call at the end of an idle conversation. */
  get pendingQuestions() {
    if (this.running || this.terminal || this.waiting) return null;
    for (let i = this.items.length - 1; i >= 0; i--) {
      const item = this.items[i];
      if (item.type === "message" && item.role === "user") return null;
      if (item.type === "call" && item.questions?.length) return { id: item.id, questions: item.questions };
    }
    return null;
  }

  hasMessage(messageId) {
    return this._messageIds.has(messageId);
  }

  relative(path) {
    if (!path) return "";
    if (this.cwd && path.startsWith(this.cwd + "/")) return path.slice(this.cwd.length + 1);
    return path;
  }

  callTitle(call) {
    const seen = new Set();
    const paths = [];
    for (const d of call.diffs) {
      if (d.path && !seen.has(d.path)) {
        seen.add(d.path);
        paths.push(d.path);
      }
    }
    if (!paths.length) {
      for (const p of call.paths) {
        if (p && !seen.has(p)) {
          seen.add(p);
          paths.push(p);
        }
      }
    }
    if (call.kind !== "edit" || !paths.length) return clean(call.title).trim() || call.kind || t("toolFallback");
    const isNew = call.diffs.length > 0 && call.diffs.every((d) => d.isNew);
    const joined = paths.map((p) => clean(this.relative(p))).join(", ");
    return t(isNew ? "writeFiles" : "editFiles", { paths: joined });
  }

  clear() {
    this.items = [];
    this._calls.clear();
    this._messageIds.clear();
    this._openTurns = [];
    this.plan = [];
    this.context = null;
    this._touched = 0;
  }

  reset() {
    this.clear();
    this.lastSeq = 0;
    this.complete = false;
  }

  applyDeleted() {
    this._setRunning(false);
  }

  _setRunning(val) {
    if (this.running !== val) {
      const firstActive = this.items.findIndex(
        (it) =>
          (it.type === "call" && (it.status === "pending" || it.status === "running")) ||
          (it.type === "message" && it.role === "user" && it.status === "pending"),
      );
      this._touch(firstActive);
      this.running = val;
    }
  }

  applySession(session) {
    if (!session) return;
    const meta = session._meta || {};
    this.title = session.title ?? this.title;
    this.model = meta.model ?? null;
    this.thinking = meta.thinking ?? null;
    this.terminal = Boolean(meta.terminal);
    this.backgroundShells = Number(meta.backgroundShells || 0);
    this.updating = Boolean(meta.updating);
    const nextCoalesce = meta.coalesce !== false;
    if (this.coalesce !== nextCoalesce) {
      this.coalesce = nextCoalesce;
      this._touch(0);
    }
    if (this.cwd !== session.cwd) this._touch(0);
    this.cwd = session.cwd;
    if (meta.running) this._setRunning(true);
    this._summary = session;
    this._reconcileSummary();
  }

  applyEvent(seq, data) {
    if (seq <= this.lastSeq) return;
    this.lastSeq = seq;
    if (data?.sessionUpdate === "_yond/history_replaced") {
      this.clear();
    } else if (data) {
      this._add(data);
    }
    this._reconcileSummary();
  }

  _reconcileSummary() {
    const s = this._summary;
    if (!s) return;
    const meta = s._meta || {};
    const summarySeq = Number(meta.lastSeq || 0);
    if (summarySeq <= this.lastSeq) {
      this._summary = null;
      this.complete = true;
      this._setRunning(Boolean(meta.running));
      if (!meta.pendingPermissions) {
        this.items.forEach((item, idx) => {
          if (item.type === "permission" && item.state === "waiting" && item.seq <= summarySeq) {
            item.state = "cancelled";
            this._touch(idx);
          }
        });
      }
      const pendingList = Array.isArray(meta.pendingMessages) ? meta.pendingMessages : meta.running ? null : [];
      if (pendingList !== null) {
        const pendingSet = new Set(pendingList);
        this._openTurns = [];
        let firstActiveIdx = -1;
        this.items.forEach((item, idx) => {
          if (item.type === "message" && item.role === "user") {
            if (item.seq <= summarySeq) {
              if (item.messageId && pendingSet.has(item.messageId)) {
                this._openTurns.push(item);
                if (firstActiveIdx < 0) firstActiveIdx = idx;
              } else if (item.status === "pending") {
                item.status = "processed";
                this._touch(idx);
              }
            } else if (item.status === "pending") {
              this._openTurns.push(item);
            }
          }
        });
        if (firstActiveIdx >= 0 && this._openTurns[0]?.status === "pending") {
          const hasReply = this.items.slice(firstActiveIdx + 1).some(
            (it) =>
              (it.type === "message" && (it.role === "agent" || it.role === "thought")) ||
              it.type === "call" ||
              it.type === "permission",
          );
          if (hasReply) {
            this._openTurns[0].status = "processed";
            this._touch(firstActiveIdx);
          }
        }
      }
    }
  }

  _add(data) {
    switch (data.sessionUpdate) {
      case "user_message_chunk":
        if (data.messageId) this._messageIds.add(data.messageId);
        this._addText("user", data);
        break;
      case "agent_message_chunk":
        this._addText("agent", data);
        break;
      case "agent_thought_chunk":
        this._addText("thought", data);
        break;
      case "tool_call":
      case "tool_call_update":
        this._addCall(data);
        break;
      case "plan":
        this._markActiveProcessed();
        this.plan = parseSteps(data.entries, "content");
        break;
      case "usage_update":
        if (typeof data.used === "number" && typeof data.size === "number" && data.size > 0) {
          this.context = { used: data.used, size: data.size };
        }
        break;
      case "_yond/permission_requested": {
        this._markActiveProcessed();
        const requestId = data.requestId;
        if (!requestId) return;
        const options = (data.options || [])
          .map((opt) => {
            if (!opt?.optionId) return null;
            const kind = String(opt.kind || "");
            const allows = kind.startsWith("allow") ? true : kind.startsWith("reject") ? false : null;
            return { id: opt.optionId, name: opt.name || opt.optionId, allows };
          })
          .filter(Boolean);
        const call = this._newCall();
        this._fillCall(call, data.toolCall);
        this.items.push({ type: "permission", requestId, call, options, seq: this.lastSeq, state: "waiting", answer: null });
        break;
      }
      case "_yond/permission_resolved": {
        const id = data.requestId;
        for (let i = this.items.length - 1; i >= 0; i--) {
          const item = this.items[i];
          if (item.type === "permission" && item.requestId === id) {
            const chosen = data.outcome?.optionId || null;
            item.answer = item.options.find((o) => o.id === chosen) || null;
            item.state = chosen ? "answered" : "cancelled";
            this._touch(i);
            break;
          }
        }
        break;
      }
      case "_yond/turn_ended": {
        const reason = data.stopReason || "error";
        const msgId = data.messageId || null;
        const finish = (msg) => {
          const next = reason === "end_turn" ? "processed" : msg.status === "pending" ? "none" : msg.status;
          if (msg.status !== next) {
            msg.status = next;
            this._touch(this.items.indexOf(msg));
          }
        };
        if (msgId) {
          const openIdx = this._openTurns.findIndex((m) => m.messageId === msgId);
          if (openIdx >= 0) this._openTurns.splice(openIdx, 1);
          for (let i = this.items.length - 1; i >= 0; i--) {
            const item = this.items[i];
            if (item.type === "message" && item.role === "user" && item.messageId === msgId) {
              finish(item);
              break;
            }
          }
        } else if (reason === "interrupted") {
          for (const msg of this._openTurns) finish(msg);
          this._openTurns = [];
          this.items.forEach((item) => {
            if (item.type === "message" && item.role === "user" && item.status === "pending") finish(item);
          });
        } else {
          const msg = this._openTurns.shift() || this.items.find((item) => item.type === "message" && item.role === "user" && item.status === "pending");
          if (msg) finish(msg);
        }
        if (reason !== "end_turn") {
          this.items.push({ type: "ending", reason, error: data.error?.message || null });
        }
        break;
      }
    }
  }

  _markActiveProcessed() {
    const first = this._openTurns[0];
    if (first && first.status === "pending") {
      first.status = "processed";
      this._touch(this.items.indexOf(first));
    }
  }

  _addText(role, data) {
    if (role !== "user") this._markActiveProcessed();
    const content = data.content || {};
    const pic = pictureOf(content);
    const text = typeof content.text === "string" ? content.text : pic ? "" : `[${content.type || "?"}]`;
    const id = data.messageId || null;
    const prev = this.items[this.items.length - 1];
    let msg;
    if (prev && prev.type === "message" && prev.role === role && prev.messageId === id) {
      msg = prev;
      msg.seq = this.lastSeq;
    } else {
      msg = { type: "message", role, messageId: id, text: "", pictures: [], _blocks: null, seq: this.lastSeq, status: role === "user" ? "pending" : null };
      this.items.push(msg);
      if (role === "user") this._openTurns.push(msg);
    }
    if (pic) {
      msg.pictures.push(pic);
    } else {
      msg.text += text;
      msg._blocks = null;
    }
    this._touch(this.items.length - 1);
  }

  _newCall() {
    return {
      type: "call",
      id: "",
      title: "",
      kind: "",
      status: "pending",
      command: null,
      output: "",
      exitCode: null,
      diffs: [],
      shown: [],
      pictures: [],
      paths: [],
      questions: [],
    };
  }

  _addCall(data) {
    this._markActiveProcessed();
    if (data.name === "update_steps") {
      if (data.rawInput?.steps) this.plan = parseSteps(data.rawInput.steps, "title");
      return;
    }
    const id = data.toolCallId;
    if (!id) return;
    let call = this._calls.get(id);
    if (!call) {
      call = this._newCall();
      this._calls.set(id, call);
      this.items.push(call);
    }
    this._fillCall(call, data);
    this._touch(this.items.lastIndexOf(call));
  }

  _fillCall(call, data) {
    if (!data) return;
    if (typeof data.title === "string") call.title = data.title;
    if (typeof data.kind === "string") call.kind = data.kind;
    if (data.status === "pending") call.status = "pending";
    else if (data.status === "in_progress") call.status = "running";
    else if (data.status === "completed") call.status = "done";
    else if (data.status === "failed") call.status = "failed";

    const rawIn = data.rawInput;
    if (rawIn && typeof rawIn === "object") {
      const cmd = rawIn.CommandLine ?? rawIn.command;
      if (typeof cmd === "string") call.command = cmd;
      const parsedQuestions = parseQuestions(rawIn.questions);
      if (parsedQuestions.length) {
        call.questions = parsedQuestions;
        call.command = formatQuestions(parsedQuestions);
        const firstQ = parsedQuestions.find((q) => q.question)?.question;
        if (firstQ && (!call.title || /^(Run )?(ask_question|AskUserQuestion)$/i.test(call.title.trim()))) {
          call.title = firstQ;
        }
      }
    }
    if (data.rawOutput && typeof data.rawOutput === "object") {
      if (typeof data.rawOutput.exit_code === "number") call.exitCode = data.rawOutput.exit_code;
      const rawErr = typeof data.rawOutput.error === "string" ? data.rawOutput.error : typeof data.rawOutput.message === "string" ? data.rawOutput.message : null;
      if (rawErr && !call.output) call.output = rawErr;
    }
    if (Array.isArray(data.locations)) {
      call.paths = data.locations.map((l) => l?.path).filter((p) => typeof p === "string");
    }
    if (typeof data.toolCallId === "string") call.id = data.toolCallId;

    const updatePictures = () => {
      if (call.shown.length) {
        call.pictures = call.shown;
      } else {
        const seen = new Set();
        call.pictures = [];
        for (const p of call.paths) {
          if (isPicturePath(p) && !seen.has(p)) {
            seen.add(p);
            call.pictures.push({ path: p, occasion: call.id });
          }
        }
      }
    };

    if (!Array.isArray(data.content)) {
      updatePictures();
      return;
    }

    call.shown = data.content.map((c) => pictureOf(c?.content)).filter(Boolean);
    updatePictures();

    let output = data.content
      .map((c) => c?.content?.text)
      .filter((t) => typeof t === "string")
      .join("\n");
    if (output.startsWith("Command exited with code ")) {
      const idx = output.indexOf("\n\nCommand output:\n");
      if (idx >= 0) output = output.slice(idx + "\n\nCommand output:\n".length);
    }
    const fenced = FENCED_RE.exec(output);
    if (fenced) {
      output = fenced[3];
      if (fenced[2] !== undefined) call.exitCode = Number(fenced[2]);
    }
    call.output = output;

    const grouped = new Map();
    for (const part of data.content) {
      if (part?.type !== "diff") continue;
      const p = String(part.path || "");
      if (!grouped.has(p)) grouped.set(p, []);
      const meta = part._meta || {};
      grouped.get(p).push({
        old: part.oldText ?? null,
        new: String(part.newText ?? ""),
        oldLine: typeof meta.oldLine === "number" ? meta.oldLine : 1,
        newLine: typeof meta.newLine === "number" ? meta.newLine : 1,
      });
    }
    call.diffs = [...grouped.entries()].map(([p, parts]) => computeDiff(p, parts));
  }

  messageStatus(item) {
    if (item.type !== "message" || item.role !== "user") return null;
    if (item.status === "pending") return this.running ? "pending" : "processed";
    return item.status === "processed" ? "processed" : null;
  }

  getBlocks(msg) {
    msg._blocks ??= parseMarkdown(msg.text);
    return msg._blocks;
  }

  changesText(diffs) {
    let added = 0;
    let removed = 0;
    for (const d of diffs) {
      added += d.added;
      removed += d.removed;
    }
    const parts = [];
    if (added > 0) parts.push(`+${added}`);
    if (removed > 0) parts.push(`-${removed}`);
    return parts.join(" ");
  }

  describeCall(call) {
    const failed = call.status === "failed" || (call.exitCode != null && call.exitCode !== 0);
    const state = failed ? "failed" : this.running && call.status !== "done" ? "going" : "done";
    const result = call.exitCode != null && call.exitCode !== 0 ? t("exitCode", { code: call.exitCode }) : this.changesText(call.diffs);
    const title = this.callTitle(call);
    const cleanedCmd = call.command ? clean(call.command) : title;
    const whole = cleanedCmd !== title || cleanedCmd.length > SHORT_TITLE || cleanedCmd.includes("\n") ? cleanedCmd : null;
    const hasDetails = Boolean(whole || call.output.trim() || call.diffs.length);
    const expanded = this.expanded.has(call.id);
    if (!expanded) {
      return { title, result, state, hasDetails, expanded: false, lines: [], hidden: 0 };
    }
    const lines = [];
    if (whole) for (const l of whole.split("\n")) lines.push({ kind: "plain", text: l });
    if (call.diffs.length) lines.push(...formatDiffLines(call.diffs, (p) => this.relative(p), clean));
    const trimmedOut = clean(call.output).replace(/\s+$/, "");
    if (trimmedOut) for (const l of trimmedOut.split("\n")) lines.push({ kind: "dim", text: l });
    const shown = lines.slice(0, MAX_CALL_LINES).map((l) =>
      l.text.length <= MAX_LINE_WIDTH ? l : { kind: l.kind, text: l.text.slice(0, MAX_LINE_WIDTH) + "…" },
    );
    return {
      title,
      result,
      state,
      hasDetails: lines.length > 0,
      expanded: true,
      lines: shown,
      hidden: Math.max(0, lines.length - MAX_CALL_LINES),
    };
  }

  callCategory(call) {
    if (call.kind === "edit" || call.kind === "delete" || call.kind === "move" || call.diffs.length > 0) return "edit";
    if (call.kind === "read") return "read";
    if (call.kind === "search") return "search";
    if (call.kind === "execute") return "execute";
    return "other";
  }

  describeGroup(calls) {
    const counts = { edit: 0, read: 0, search: 0, execute: 0, other: 0 };
    const diffs = [];
    let failed = false;
    let going = false;
    for (const c of calls) {
      counts[this.callCategory(c)]++;
      if (c.diffs.length) diffs.push(...c.diffs);
      if (c.status === "failed" || (c.exitCode != null && c.exitCode !== 0)) failed = true;
      else if (this.running && c.status !== "done") going = true;
    }
    const keys = [
      ["edit", "groupEdit"],
      ["read", "groupRead"],
      ["search", "groupSearch"],
      ["execute", "groupExecute"],
      ["other", "groupOther"],
    ];
    const parts = [];
    for (const [cat, key] of keys) {
      if (counts[cat] > 0) parts.push(tPlural(key, counts[cat]));
    }
    let title;
    if (parts.length <= 1) title = parts[0] || "";
    else if (parts.length === 2) title = `${parts[0]} ${t("listAnd")} ${parts[1]}`;
    else title = `${parts.slice(0, -1).join(", ")} ${t("listAnd")} ${parts[parts.length - 1]}`;
    const key = calls[0].id;
    return {
      key,
      title,
      result: this.changesText(diffs),
      state: failed ? "failed" : going ? "going" : "done",
      expanded: this.expandedGroups.has(key),
    };
  }

  describeQuestion(perm) {
    const title = `${this.callTitle(perm.call)} ${this.changesText(perm.call.diffs)}`.trimEnd();
    const command = perm.call.command && perm.call.command !== perm.call.title ? clean(perm.call.command) : null;
    const lines = perm.call.diffs.length ? formatDiffLines(perm.call.diffs, (p) => this.relative(p), clean) : [];
    return { title, command, lines };
  }
}
