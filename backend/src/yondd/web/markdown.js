// Safe, dependency-free Markdown parser & DOM renderer ported from core/Markdown.kt + core/Clean.kt.
// Builds DOM nodes with textContent only (no innerHTML).

const ANSI_SEQ = /\u001b\[[0-?]*[ -/]*[@-~]|\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)/g;
const HARMFUL = /[\u0000-\u0008\u000b-\u001f\u007f-\u009f\u200e\u200f\u202a-\u202e\u2066-\u2069]/g;

export function clean(text) {
  if (!text) return "";
  return String(text).replace(ANSI_SEQ, "").replace(/\t/g, "    ").replace(HARMFUL, "");
}

const IMAGE_EXT = new Set(["png", "jpg", "jpeg", "gif", "webp", "bmp"]);
const URL_SCHEME = /^([a-z][a-z0-9+.-]*:|\/\/)/i;

export function isPicturePath(path) {
  const dot = path.lastIndexOf(".");
  if (dot < 0) return false;
  return IMAGE_EXT.has(path.slice(dot + 1).toLowerCase());
}

const FENCE_RE = /^ {0,3}(`{3,}|~{3,}) *([^`]*)$/;
const HEADING_RE = /^ {0,3}(#{1,6})(?: +(.*))?$/;
const ITEM_RE = /^( *)([-*+]|\d{1,9}[.)])( +|$)(.*)$/;
const DELIM_RE = /^:?-+:?$/;
const TASK_RE = /^\[([ xX])] +(.*)$/;
const MAX_DEPTH = 16;

function indentOf(line) {
  let i = 0;
  while (i < line.length && line[i] === " ") i++;
  return i;
}

function unindent(line, cols) {
  return line.slice(Math.min(cols, indentOf(line)));
}

function isRule(line) {
  if (indentOf(line) > 3) return false;
  const marks = line.replace(/ /g, "");
  return marks.length >= 3 && (marks[0] === "-" || marks[0] === "*" || marks[0] === "_") && [...marks].every((c) => c === marks[0]);
}

function isQuote(line) {
  return indentOf(line) <= 3 && line.trimStart().startsWith(">");
}

function isClosing(line, mark) {
  if (indentOf(line) > 3) return false;
  const trimmed = line.trim();
  return trimmed.length >= mark.length && [...trimmed].every((c) => c === mark[0]);
}

function splitCells(line) {
  const cells = [];
  let cell = "";
  const text = line.trim().replace(/^\|/, "");
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (ch !== "|") cell += ch;
    else if (i > 0 && text[i - 1] === "\\") cell = cell.slice(0, -1) + "|";
    else {
      cells.push(cell.trim());
      cell = "";
    }
  }
  if (cell.trim()) cells.push(cell.trim());
  return cells;
}

function isTable(lines, i) {
  if (i + 1 >= lines.length || !lines[i].includes("|") || !lines[i + 1].includes("-") || !lines[i + 1].includes("|")) return false;
  const delim = splitCells(lines[i + 1]);
  return delim.length > 0 && delim.every((c) => DELIM_RE.test(c)) && delim.length === splitCells(lines[i]).length;
}

function continues(line) {
  if (!line.trim() || FENCE_RE.test(line) || isRule(line) || HEADING_RE.test(line) || isQuote(line)) return false;
  const m = ITEM_RE.exec(line);
  if (!m) return true;
  const [, , mark, , rest] = m;
  return !rest.trim() || (mark.length > 1 && mark.slice(0, -1) !== "1" && indentOf(line) < 2);
}

function parseBlocks(lines, outer, depth, out) {
  let place = { ...outer };
  const add = (block) => {
    out.push(block);
    place = { ...place, marker: null };
  };
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    if (!line.trim()) {
      i++;
      continue;
    }
    const fenced = FENCE_RE.exec(line);
    const listed = depth < MAX_DEPTH ? ITEM_RE.exec(line) : null;
    if (fenced) {
      const ind = indentOf(line);
      const [, mark, info] = fenced;
      let end = lines.length;
      for (let j = i + 1; j < lines.length; j++) {
        if (isClosing(lines[j], mark)) {
          end = j;
          break;
        }
      }
      const last = end === lines.length && end > i + 1 && lines[end - 1] === "" ? end - 1 : end;
      if (place.marker != null) add({ type: "paragraph", place, text: { text: "", spans: [] } });
      const lang = info.trim().split(" ")[0] || "";
      const code = lines.slice(i + 1, last).map((l) => unindent(l, ind)).join("\n");
      add({ type: "code", place, language: lang, code });
      i = end + 1;
    } else if (isRule(line)) {
      add({ type: "rule", place });
      i++;
    } else if (HEADING_RE.test(line)) {
      const [, marks, raw = ""] = HEADING_RE.exec(line);
      const trimmedEnd = raw.trimEnd().replace(/#+$/, "");
      const content = !trimmedEnd || trimmedEnd.endsWith(" ") ? trimmedEnd.trim() : raw.trim();
      add({ type: "heading", place, level: marks.length, text: parseInline(content) });
      i++;
    } else if (depth < MAX_DEPTH && isQuote(line)) {
      const inside = [];
      while (i < lines.length && (isQuote(lines[i]) || (inside.length && inside[inside.length - 1].trim() && continues(lines[i])))) {
        if (isQuote(lines[i])) {
          const rest = lines[i].trimStart().slice(1);
          inside.push(rest.startsWith(" ") ? rest.slice(1) : rest);
        } else {
          inside.push(lines[i]);
        }
        i++;
      }
      parseBlocks(inside, { ...place, quotes: place.quotes + 1 }, depth + 1, out);
      place = { ...place, marker: null };
    } else if (listed) {
      i = parseListItem(lines, i, listed, place, depth, out);
      place = { ...place, marker: null };
    } else if (indentOf(line) >= 4) {
      let end = i;
      while (end < lines.length && (!lines[end].trim() || indentOf(lines[end]) >= 4)) end++;
      let last = end;
      while (last > i && !lines[last - 1].trim()) last--;
      if (place.marker != null) add({ type: "paragraph", place, text: { text: "", spans: [] } });
      add({ type: "code", place, language: "", code: lines.slice(i, last).map((l) => unindent(l, 4)).join("\n") });
      i = end;
    } else if (isTable(lines, i)) {
      let end = i + 2;
      while (end < lines.length && lines[end].trim() && lines[end].includes("|")) end++;
      const alignments = splitCells(lines[i + 1]).map((c) => (!c.endsWith(":") ? "left" : c.startsWith(":") ? "center" : "right"));
      const rawRows = [lines[i], ...lines.slice(i + 2, end)];
      const rows = rawRows.map((l) => {
        const c = splitCells(l);
        return alignments.map((_, idx) => parseInline(c[idx] || ""));
      });
      add({ type: "table", place, rows, alignments });
      i = end;
    } else {
      let end = i + 1;
      while (end < lines.length && continues(lines[end]) && !isTable(lines, end)) end++;
      add({ type: "paragraph", place, text: parseInline(lines.slice(i, end).map((l) => l.trimStart()).join("\n")) });
      i = end;
    }
  }
}

function parseListItem(lines, start, match, outer, depth, out) {
  const [, indentation, mark, space, rest] = match;
  const content = indentation.length + mark.length + (space.length >= 1 && space.length <= 4 ? space.length : 1);
  const inside = [];
  const done = TASK_RE.exec(rest);
  inside.push(done ? done[2] : space.length > 4 ? space.slice(1) + rest : rest);
  let i = start + 1;
  while (i < lines.length) {
    const line = lines[i];
    const ind = indentOf(line);
    const belongs =
      !line.trim() ||
      ind >= content ||
      (ind >= indentation.length + 2 && ITEM_RE.test(line)) ||
      (inside[inside.length - 1].trim() && !FENCE_RE.test(inside[inside.length - 1]) && !ITEM_RE.test(line) && continues(line));
    if (!belongs) break;
    inside.push(unindent(line, Math.min(content, ITEM_RE.test(line) ? ind : content)));
    i++;
  }
  const marker = done ? (done[1] === " " ? "☐" : "☑") : mark.length === 1 ? "•" : mark;
  const place = { quotes: outer.quotes, indent: outer.indent + marker.length + 1, marker };
  if (inside.every((l) => !l.trim())) out.push({ type: "paragraph", place, text: { text: "", spans: [] } });
  else parseBlocks(inside, place, depth + 1, out);
  return i;
}

export function parseMarkdown(text) {
  const out = [];
  parseBlocks(clean(text).split("\n"), { quotes: 0, indent: 0, marker: null }, 0, out);
  return out;
}

// --- Inline parser ---

const MAX_URL = 4000;
const ESCAPABLE = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";
const ENTITIES = { "&amp;": "&", "&lt;": "<", "&gt;": ">", "&quot;": '"', "&#39;": "'", "&nbsp;": "\u00a0" };
const DOMAIN_RE = /^(?:[a-z][a-z0-9+.-]*:\/\/)?(?:[^/@\s]*@)?((?:[a-z0-9-]+\.)+[a-z]{2,}|\d+\.\d+\.\d+\.\d+)(?:[:/?#].*)?$/i;

function isUrl(text, at = 0) {
  return text.startsWith("https://", at) || text.startsWith("http://", at);
}

function isSpace(ch) {
  return !ch || /\s/.test(ch);
}

function isWordChar(ch) {
  return !!ch && /[\p{L}\p{N}]/u.test(ch);
}

function isPunct(ch) {
  return !!ch && !isWordChar(ch) && !isSpace(ch);
}

function pretends(text, url) {
  if (!isUrl(url.toLowerCase())) return false;
  const shown = DOMAIN_RE.exec(text.trim())?.[1]?.toLowerCase();
  if (!shown) return false;
  const real = DOMAIN_RE.exec(url)?.[1]?.toLowerCase();
  if (!real) return true;
  return shown.replace(/^www\./, "") !== real.replace(/^www\./, "");
}

function parseInline(source) {
  if (!/[\\`*_~[<&\n:]/.test(source)) return { text: source, spans: [] };
  const pieces = [];
  const marks = [];
  const brackets = [];
  const unclosed = new Set();
  let plain = "";
  let i = 0;

  const flush = () => {
    if (plain) pieces.push({ text: plain, canOpen: false, canClose: false, length: plain.length, active: false });
    plain = "";
  };
  const styled = (text, style, url = null) => {
    flush();
    pieces.push({ text: "", active: false });
    pieces.push({ text, active: false });
    pieces.push({ text: "", active: false });
    marks.push({ from: pieces.length - 3, to: pieces.length - 1, style, url });
  };
  const runLength = (ch, at = i) => {
    let end = at;
    while (end < source.length && source[end] === ch) end++;
    return end - at;
  };
  const emphasize = (bottom) => {
    const limits = new Map();
    let idx = bottom;
    while (idx < pieces.length) {
      const closer = pieces[idx];
      if (!closer.active || !closer.canClose || !closer.text) {
        idx++;
        continue;
      }
      const ch = closer.text[0];
      const kind = `${ch}${closer.canOpen}${closer.length % 3}`;
      const limit = limits.get(kind) ?? bottom;
      let found = -1;
      for (let j = idx - 1; j >= limit; j--) {
        const opener = pieces[j];
        if (
          opener.active &&
          opener.canOpen &&
          opener.text &&
          opener.text[0] === ch &&
          !((opener.canClose || closer.canOpen) && (opener.length + closer.length) % 3 === 0 && (opener.length % 3 !== 0 || closer.length % 3 !== 0))
        ) {
          found = j;
          break;
        }
      }
      if (found < 0) {
        limits.set(kind, idx);
        if (!closer.canOpen) closer.active = false;
        idx++;
        continue;
      }
      const opener = pieces[found];
      const used = opener.text.length >= 2 && closer.text.length >= 2 ? 2 : 1;
      opener.text = opener.text.slice(0, -used);
      closer.text = closer.text.slice(0, -used);
      marks.push({ from: found, to: idx, style: ch === "~" ? "strike" : used === 2 ? "bold" : "italic", url: null });
      for (let b = found + 1; b < idx; b++) pieces[b].active = false;
    }
    for (let j = bottom; j < pieces.length; j++) pieces[j].active = false;
  };
  const target = (start) => {
    if (source[start] !== "(") return null;
    let at = start + 1;
    while (at < source.length && isSpace(source[at])) at++;
    let url = "";
    if (source[at] === "<") {
      const end = source.indexOf(">", at);
      if (end < 0 || end - at > MAX_URL) return null;
      url = source.slice(at + 1, end);
      at = end + 1;
    } else {
      const from = at;
      let depth = 0;
      while (at < source.length && !isSpace(source[at]) && at - from < MAX_URL) {
        if (source[at] === "(") depth++;
        if (source[at] === ")" && depth-- === 0) break;
        at++;
      }
      url = source.slice(from, at);
    }
    while (at < source.length && isSpace(source[at])) at++;
    const quote = source[at];
    if (quote === '"' || quote === "'") {
      const qEnd = source.indexOf(quote, at + 1);
      if (qEnd < 0) return null;
      at = qEnd + 1;
      while (at < source.length && isSpace(source[at])) at++;
    }
    return source[at] === ")" ? [url, at + 1] : null;
  };

  while (i < source.length) {
    const ch = source[i];
    if (ch === "\\") {
      const next = source[i + 1];
      if (next === "\n") {
        plain += "\n";
        i += 2;
      } else if (next && ESCAPABLE.includes(next)) {
        plain += next;
        i += 2;
      } else {
        plain += "\\";
        i++;
      }
    } else if (ch === "\n") {
      plain = plain.replace(/ +$/, "") + "\n";
      i++;
    } else if (ch === "`") {
      const len = runLength("`");
      let end = i + len;
      let matched = false;
      if (!unclosed.has(len)) {
        while (true) {
          end = source.indexOf("`", end);
          if (end < 0) break;
          const found = runLength("`", end);
          if (found === len) {
            let txt = source.slice(i + len, end).replace(/\n/g, " ");
            if (txt.length > 2 && txt.startsWith(" ") && txt.endsWith(" ") && txt.trim()) txt = txt.slice(1, -1);
            styled(txt, "code");
            i = end + len;
            matched = true;
            break;
          }
          end += found;
        }
        if (!matched) unclosed.add(len);
      }
      if (!matched) {
        plain += source.slice(i, i + len);
        i += len;
      }
    } else if (ch === "*" || ch === "_" || ch === "~") {
      const len = runLength(ch);
      const before = source[i - 1] || " ";
      const after = source[i + len] || " ";
      const left = !isSpace(after) && (!isPunct(after) || isSpace(before) || isPunct(before));
      const right = !isSpace(before) && (!isPunct(before) || isSpace(after) || isPunct(after));
      const canOpen = ch === "_" ? left && (!right || isPunct(before)) : left;
      const canClose = ch === "_" ? right && (!left || isPunct(after)) : right;
      flush();
      const active = ch === "~" ? len === 2 && (canOpen || canClose) : canOpen || canClose;
      pieces.push({ text: ch.repeat(len), canOpen: active && canOpen, canClose: active && canClose, length: len, active });
      i += len;
    } else if (ch === "!" && source.startsWith("![", i)) {
      flush();
      brackets.push({ piece: pieces.length, image: true });
      pieces.push({ text: "![", active: false });
      i += 2;
    } else if (ch === "[") {
      flush();
      brackets.push({ piece: pieces.length, image: false });
      pieces.push({ text: "[", active: false });
      i++;
    } else if (ch === "]") {
      const bracket = brackets.pop();
      const t = bracket ? target(i + 1) : null;
      if (!bracket || !t) {
        plain += "]";
        i++;
      } else {
        const [url, end] = t;
        flush();
        emphasize(bracket.piece + 1);
        pieces[bracket.piece].text = "";
        const txt = pieces.slice(bracket.piece).map((p) => p.text).join("");
        pieces.push({ text: txt.trim() ? "" : url, active: false });
        pieces.push({ text: "", active: false });
        marks.push({ from: bracket.piece, to: pieces.length - 1, style: "link", url });
        if (pretends(txt, url)) plain += ` (${url})`;
        if (!bracket.image) brackets.length = 0;
        i = end;
      }
    } else if (ch === "<") {
      const end = source.indexOf(">", i);
      const inside = end > i && end - i <= MAX_URL ? source.slice(i + 1, end) : "";
      if (inside && isUrl(inside) && !/\s/.test(inside)) {
        styled(inside, "link", inside);
        i = end + 1;
      } else if (inside && inside.trim().replace(/[ /]+$/, "").toLowerCase() === "br") {
        plain += "\n";
        i = end + 1;
      } else {
        plain += "<";
        i++;
      }
    } else if (ch === "&") {
      const ent = Object.keys(ENTITIES).find((k) => source.startsWith(k, i));
      if (ent) {
        plain += ENTITIES[ent];
        i += ent.length;
      } else {
        plain += "&";
        i++;
      }
    } else if (ch === "h" && isUrl(source, i) && !isWordChar(source[i - 1]) && brackets.length === 0) {
      let end = i;
      while (end < source.length && !isSpace(source[end]) && !'<>`|"'.includes(source[end])) end++;
      while (
        end > i &&
        (".,;:!?'*_~]".includes(source[end - 1]) ||
          (source[end - 1] === ")" &&
            source.slice(i, end).split(")").length > source.slice(i, end).split("(").length))
      ) {
        end--;
      }
      styled(source.slice(i, end), "link", source.slice(i, end));
      i = end;
    } else {
      plain += ch;
      i++;
    }
  }

  flush();
  emphasize(0);
  let text = "";
  const starts = new Array(pieces.length + 1);
  for (let p = 0; p < pieces.length; p++) {
    starts[p] = text.length;
    text += pieces[p].text;
  }
  starts[pieces.length] = text.length;
  const spans = [];
  for (let m = marks.length - 1; m >= 0; m--) {
    const mk = marks[m];
    const start = starts[mk.from + 1];
    const end = starts[mk.to];
    if (start < end) spans.push({ start, end, style: mk.style, url: mk.url });
  }
  spans.sort((a, b) => a.start - b.start || b.end - a.end);
  return { text, spans };
}

export function linkedPictures(blocks, occasion) {
  const seen = new Set();
  const out = [];
  const collect = (styled) => {
    for (const span of styled.spans) {
      if (span.style !== "link" || !span.url || !isPicturePath(span.url)) continue;
      const isFile = span.url.startsWith("file://");
      if (!isFile && URL_SCHEME.test(span.url)) continue;
      let path = isFile ? span.url.slice(7) : span.url;
      try {
        path = decodeURIComponent(path);
      } catch {
        // leave malformed percent escapes as-is
      }
      if (!seen.has(path)) {
        seen.add(path);
        out.push({ path, occasion: occasion || "" });
      }
    }
  };
  for (const b of blocks) {
    if (b.type === "paragraph" || b.type === "heading") collect(b.text);
    else if (b.type === "table") for (const row of b.rows) for (const cell of row) collect(cell);
  }
  return out;
}

// --- Safe DOM rendering ---

function safeHref(url) {
  if (!url) return null;
  const lower = url.trim().toLowerCase();
  return lower.startsWith("https://") || lower.startsWith("http://") ? url.trim() : null;
}

function appendStyledRange(parent, text, spans, from, to, index) {
  let pos = from;
  let i = index;
  while (i < spans.length) {
    const s = spans[i];
    if (s.start >= to) break;
    if (s.start < pos || s.end > to) {
      i++;
      continue;
    }
    if (s.start > pos) parent.append(document.createTextNode(text.slice(pos, s.start)));
    let el;
    if (s.style === "bold") el = document.createElement("strong");
    else if (s.style === "italic") el = document.createElement("em");
    else if (s.style === "code") el = document.createElement("code");
    else if (s.style === "strike") el = document.createElement("del");
    else if (s.style === "link") {
      const href = safeHref(s.url);
      if (href) {
        el = document.createElement("a");
        el.href = href;
        el.target = "_blank";
        el.rel = "noopener noreferrer";
      } else {
        el = document.createElement("span");
        el.className = "md-local-link";
      }
    } else {
      el = document.createElement("span");
    }
    i = appendStyledRange(el, text, spans, s.start, s.end, i + 1);
    parent.append(el);
    pos = s.end;
  }
  if (pos < to) parent.append(document.createTextNode(text.slice(pos, to)));
  return i;
}

export function renderStyled(styled, marker = null) {
  const frag = document.createDocumentFragment();
  if (marker) {
    const m = document.createElement("span");
    m.className = "md-marker";
    m.textContent = marker + " ";
    frag.append(m);
  }
  appendStyledRange(frag, styled.text, styled.spans, 0, styled.text.length, 0);
  return frag;
}

export function renderBlock(block, thought, onCopy, copyLabel = "Copy") {
  const wrap = document.createElement("div");
  wrap.className = "md-block" + (thought ? " thought" : "") + (block.place.quotes > 0 ? " quoted" : "");
  const indentPx = Math.min(block.place.quotes * 12 + block.place.indent * 7, 120);
  if (indentPx > 0) wrap.style.paddingLeft = `${indentPx}px`;
  if (block.place.quotes > 0) wrap.classList.add("has-quote-bar");

  if (block.type === "paragraph") {
    const p = document.createElement("p");
    p.className = "md-p";
    p.append(renderStyled(block.text, block.place.marker));
    wrap.append(p);
  } else if (block.type === "heading") {
    const tag = `h${Math.min(Math.max(block.level, 1), 6)}`;
    const h = document.createElement(tag);
    h.className = `md-h md-h${block.level}`;
    h.append(renderStyled(block.text, block.place.marker));
    wrap.append(h);
  } else if (block.type === "rule") {
    const hr = document.createElement("hr");
    hr.className = "md-hr";
    wrap.append(hr);
  } else if (block.type === "code") {
    const box = document.createElement("div");
    box.className = "md-code-box";
    const bar = document.createElement("div");
    bar.className = "md-code-bar";
    const lang = document.createElement("span");
    lang.className = "md-code-lang";
    lang.textContent = block.language || "";
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "btn-tiny copy-btn";
    btn.textContent = copyLabel;
    btn.addEventListener("click", () => onCopy?.(block.code, btn));
    bar.append(lang, btn);
    const pre = document.createElement("pre");
    const code = document.createElement("code");
    code.textContent = block.code;
    pre.append(code);
    box.append(bar, pre);
    wrap.append(box);
  } else if (block.type === "table") {
    const scroller = document.createElement("div");
    scroller.className = "md-table-wrap";
    const table = document.createElement("table");
    table.className = "md-table";
    block.rows.forEach((row, rIdx) => {
      const tr = document.createElement("tr");
      row.forEach((cell, cIdx) => {
        const td = document.createElement(rIdx === 0 ? "th" : "td");
        td.style.textAlign = block.alignments[cIdx] || "left";
        td.append(renderStyled(cell));
        tr.append(td);
      });
      table.append(tr);
    });
    scroller.append(table);
    wrap.append(scroller);
  }
  return wrap;
}
