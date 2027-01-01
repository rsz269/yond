import json
import random
import time

from yondd.agents import agy
from yondd.diffs import compact
from yondd.hub import Hub
from yondd.store import Store


def edit(old, new, **more):
    return {"sessionUpdate": "tool_call", "content": [{"type": "diff", "path": "/p/a", "oldText": old, "newText": new, **more}]}


def text(*lines):
    return "".join(f"{line}\n" for line in lines)


def test_only_what_changed_is_kept():
    old = [f"line {i}" for i in range(1, 1001)]
    new = [*old[:99], "changed", *old[100:800], "added", *old[800:]]
    first, second = compact(edit(text(*old), text(*new)))["content"]
    assert first["oldText"].split("\n") == old[96:103] and first["newText"].split("\n") == [*old[96:99], "changed", *old[100:103]]
    assert first["_meta"] == {"oldLine": 97, "newLine": 97} and first["path"] == "/p/a"
    assert second["_meta"] == {"oldLine": 798, "newLine": 798} and "added" in second["newText"]


def test_what_stays_as_it_is():
    for update in (
        edit(None, "new file\n"),
        {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "x"}},
        {"sessionUpdate": "tool_call_update", "content": [{"type": "content", "content": {"type": "text", "text": "x"}}]},
        {"sessionUpdate": "plan"},
    ):
        assert compact(update) == update
    once = compact(edit("a\nb\n", "a\nc\n"))
    assert compact(once) == once
    assert compact({"toolCall": edit("a\n", "b\n")})["toolCall"] == compact(edit("a\n", "b\n"))


def test_claudes_repetitions():
    def call(**more):
        return {"sessionUpdate": "tool_call_update", "toolCallId": "1", **more}

    def text(text):
        return {"type": "content", "content": {"type": "text", "text": text}}

    about = {"claudeCode": {"toolResponse": {"originalFile": "long"}}}
    command = call(_meta=about, rawInput={"command": "ls", "description": "List"}, content=[text("List")])
    assert compact(command) == call(_meta={}, rawInput={"command": "ls", "description": "List"}, content=[])
    assert compact(call(_meta=about, content=[text("a")], rawOutput="a")) == call(_meta={}, content=[text("a")])
    assert compact(call(_meta=about, rawInput={"file_path": "/f", "content": "long"})) == call(_meta={}, rawInput={"file_path": "/f"})
    assert compact(call(rawOutput={"exit_code": 1})) == call(rawOutput={"exit_code": 1})
    usage = {"sessionUpdate": "usage_update", "used": 1, "size": 2}
    assert compact(usage | {"cost": {}, "_meta": {}}) == usage


def test_the_parts_make_the_same_change():
    rng = random.Random(1)
    for _ in range(300):
        old = [rng.choice("abcde") for _ in range(rng.randrange(60))]
        new = [line for line in old if rng.random() > 0.1]
        for _ in range(rng.randrange(4)):
            new.insert(rng.randrange(len(new) + 1), rng.choice("abcxyz"))
        before, after = "\n".join(old), "\n".join(new)
        lines, shift = before.split("\n"), 0
        for part in compact(edit(before, after))["content"]:
            if before == after:
                continue
            was, now = part["oldText"].split("\n"), part["newText"].split("\n")
            if part["oldText"] == "" and lines != [""] and part["_meta"]["oldLine"] == 1 and len(lines) != 1 and lines[0] != "":
                was = []
            start = part["_meta"]["oldLine"] - 1 + shift
            assert lines[start : start + len(was)] == was
            lines[start : start + len(was)] = now
            shift += len(now) - len(was)
        assert "\n".join(lines) == after


def test_big_rewrites_do_not_take_long():
    started = time.monotonic()
    compact(edit(text(*range(20_000)), text(*(f"new {i}" for i in range(20_000)))))
    compact(edit(text(*(i % 7 for i in range(4_000))), text(*(i % 5 for i in range(4_000)))))
    rng = random.Random(1)
    for lines, kinds in ((3_000, 150), (9_000, 150), (20_000, 400), (20_000, 20_000)):  # with much that is the same
        compact(edit(text(*(rng.randrange(kinds) for _ in range(lines))), text(*(rng.randrange(kinds) for _ in range(lines)))))
    assert time.monotonic() - started < 10


def test_what_was_stored_before(tmp_path):
    store = Store(tmp_path / "db")
    store.add_session("a", "/p", "agy", imported=True)
    store.add_session("b", "/p", "agy", imported=True)
    for update in (edit(text(*range(1000)), text(*range(1001))), {"sessionUpdate": "plan"}):
        store.append("a", update)
    store.append("b", {"sessionUpdate": "plan"})
    for _ in range(2):
        Hub(store, [agy(["true"])])
        kinds = [json.loads(event["data"])["sessionUpdate"] for event in store.events("a", 0, 10)]
        assert kinds == ["_yond/history_replaced", "tool_call", "plan"]
        assert len(store.events("a", 0, 10)[1]["data"]) < 300 and store.last_seq("a") == 5 and store.last_seq("b") == 1
