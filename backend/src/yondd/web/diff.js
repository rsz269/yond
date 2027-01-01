// Myers line diff with hunk grouping, ported from core/Diff.kt.

const MAX_CHANGES = 1000;

function splitLines(text) {
  if (!text) return [];
  const trimmed = text.endsWith("\n") ? text.slice(0, -1) : text;
  return trimmed.split("\n");
}

function common(oldLines, newLines) {
  if (!oldLines.length || !newLines.length) return [];
  const max = Math.min(oldLines.length + newLines.length, MAX_CHANGES);
  const reach = new Int32Array(2 * max + 2);
  const history = [];
  for (let changes = 0; changes <= max; changes++) {
    history.push(reach.slice(max - changes, max + changes + 1));
    for (let k = -changes; k <= changes; k += 2) {
      let a =
        k === -changes || (k !== changes && reach[max + k - 1] < reach[max + k + 1])
          ? reach[max + k + 1]
          : reach[max + k - 1] + 1;
      while (a < oldLines.length && a - k < newLines.length && oldLines[a] === newLines[a - k]) a++;
      reach[max + k] = a;
      if (a >= oldLines.length && a - k >= newLines.length) {
        return trace(oldLines.length, newLines.length, history);
      }
    }
  }
  return [];
}

function trace(oldSize, newSize, history) {
  const pairs = [];
  let a = oldSize;
  let b = newSize;
  for (let changes = history.length - 1; changes >= 1; changes--) {
    const before = history[changes];
    const k = a - b;
    const down = k === -changes || (k !== changes && before[k - 1 + changes] < before[k + 1 + changes]);
    const fromK = down ? k + 1 : k - 1;
    const fromA = before[fromK + changes];
    const startA = down ? fromA : fromA + 1;
    while (a > startA) pairs.push([--a, --b]);
    a = fromA;
    b = fromA - fromK;
  }
  while (a > 0 && b > 0) pairs.push([--a, --b]);
  pairs.reverse();
  return pairs;
}

function compare(oldLines, newLines) {
  const shorter = Math.min(oldLines.length, newLines.length);
  let head = 0;
  while (head < shorter && oldLines[head] === newLines[head]) head++;
  let tail = 0;
  while (tail < shorter - head && oldLines[oldLines.length - 1 - tail] === newLines[newLines.length - 1 - tail]) tail++;

  const out = [];
  for (let i = 0; i < head; i++) out.push({ kind: "same", number: i + 1, text: newLines[i] });
  const kept = common(oldLines.slice(head, oldLines.length - tail), newLines.slice(head, newLines.length - tail));
  let a = head;
  let b = head;
  const emitChange = (untilA, untilB) => {
    while (a < untilA) out.push({ kind: "removed", number: a + 1, text: oldLines[a++] });
    while (b < untilB) out.push({ kind: "added", number: b + 1, text: newLines[b++] });
  };
  for (const [ka, kb] of kept) {
    emitChange(head + ka, head + kb);
    out.push({ kind: "same", number: b + 1, text: newLines[b] });
    a++;
    b++;
  }
  emitChange(oldLines.length - tail, newLines.length - tail);
  while (b < newLines.length) out.push({ kind: "same", number: b + 1, text: newLines[b++] });
  return out;
}

function groupHunks(lines, context = 2) {
  const hunks = [];
  let i = 0;
  while (true) {
    while (i < lines.length && lines[i].kind === "same") i++;
    if (i === lines.length) return hunks;
    const start = Math.max(0, i - context);
    let end = i;
    while (i < lines.length && i - end <= 2 * context) {
      if (lines[i++].kind !== "same") end = i;
    }
    i = Math.min(end + context, lines.length);
    hunks.push(lines.slice(start, i));
  }
}

export function computeDiff(path, parts) {
  let added = 0;
  let removed = 0;
  const hunks = [];
  const isNew = parts.length > 0 && parts.every((p) => p.old == null);
  for (const part of parts) {
    const raw = compare(splitLines(part.old || ""), splitLines(part.new || ""));
    const oldLine = part.oldLine || 1;
    const newLine = part.newLine || 1;
    const shifted =
      oldLine === 1 && newLine === 1
        ? raw
        : raw.map((line) => ({
            kind: line.kind,
            number: line.number - 1 + (line.kind === "removed" ? oldLine : newLine),
            text: line.text,
          }));
    for (const line of shifted) {
      if (line.kind === "added") added++;
      else if (line.kind === "removed") removed++;
    }
    hunks.push(...groupHunks(shifted, 2));
  }
  return { path, isNew, added, removed, hunks };
}

export function formatDiffLines(diffs, relativeFn, cleanFn) {
  const out = [];
  for (const diff of diffs) {
    if (diffs.length > 1) out.push({ kind: "plain", text: cleanFn(relativeFn(diff.path)) });
    const hunks = diff.hunks;
    let maxNum = 1;
    if (hunks.length) {
      const last = hunks[hunks.length - 1];
      for (const l of last) if (l.number > maxNum) maxNum = l.number;
    }
    const width = String(maxNum).length;
    for (let i = 0; i < hunks.length; i++) {
      if (i > 0) out.push({ kind: "dim", text: "⋯" });
      for (const line of hunks[i]) {
        const sign = line.kind === "removed" ? "-" : line.kind === "added" ? "+" : " ";
        const kind = line.kind === "same" ? "dim" : line.kind;
        out.push({ kind, text: `${String(line.number).padStart(width, " ")} ${sign} ${cleanFn(line.text)}` });
      }
    }
  }
  return out;
}
