"""An ACP agent for tests. Sessions live in $FAKE_AGENT_STATE, so they survive restarts, as agy's do."""

import json
import os
import sys
import threading
import time

CLAUDE = "claude" in sys.argv  # behave like claude-agent-acp
PATH = os.environ["FAKE_AGENT_STATE"] + (".claude" if CLAUDE else "")
state = json.load(open(PATH)) if os.path.exists(PATH) else {"sessions": {}, "starts": 0}
state["starts"] += 1
loaded, answers, lock = set(), {}, threading.Lock()
cancelled = threading.Event()
saving = threading.Lock()


def save():
    with saving:
        with open(PATH + ".tmp", "w") as f:
            json.dump(state, f)
        os.replace(PATH + ".tmp", PATH)


def send(**message):
    with lock:
        print(json.dumps({"jsonrpc": "2.0", **message}), flush=True)


def update(session, **fields):
    send(method="session/update", params={"sessionId": session, "update": fields})


def say(session, text, record=True):
    if record:
        state["sessions"][session]["history"].append(["agent_message_chunk", text])
        save()
    update(session, sessionUpdate="agent_message_chunk", content={"type": "text", "text": text})


chosen = {}  # session -> option -> value; like agy, we forget it when we exit
OPTIONS = [
    {"id": "model", "category": "model", "currentValue": "gemini-4-neon", "options": [{"value": "gemini-4-neon", "name": "Gemini Neon"}, {"value": "claude", "name": "Claude"}]},
    {"id": "thought_level", "category": "thought_level", "currentValue": "high", "options": [{"value": "low", "name": "Low"}, {"value": "high", "name": "High"}]},
    {"id": "mode", "category": "mode", "currentValue": "default",
     "options": [{"value": "default", "name": "Default"}, {"value": "accept-edits", "name": "Accept edits"}]},
]


def options(session):
    """Claude has only the low level here."""
    found = [option | {"currentValue": chosen.get(session, {}).get(option["id"], option["currentValue"])} for option in OPTIONS]
    if found[0]["currentValue"] == "claude":
        found[1] = found[1] | {"currentValue": "low", "options": found[1]["options"][:1]}
    return found


USAGE = """### Session
- Context: 0 / 1048576 tokens (0%)

### Quota
- **Gemini Models**
  - Weekly Limit Remaining: 10% (resets 2027-01-03 12:41 ZONE)
  - Five Hour Limit Remaining: 95% (resets 2027-01-01 18:46 ZONE)
- **Claude and GPT models**
  - Weekly Limit Remaining: 100%
  - Five Hour Limit Remaining: 100%"""


def described(prompt):
    """The text, and how many pictures came with it."""
    pictures = [block for block in prompt if block["type"] == "image"]
    for block in pictures:
        assert block["mimeType"].startswith("image/") and len(block["data"]) > 20
    return "".join(block.get("text", "") for block in prompt), len(pictures)


def turn(id, session, said):
    text, pictures = said  # like agy, we do not repeat pictures later
    state["sessions"][session]["history"].append(["user_message_chunk", text])
    save()
    reason = "end_turn"
    if text == "crash":
        say(session, "about to crash")
        os._exit(1)
    elif text == "fail":
        return send(id=id, error={"code": -32000, "message": "quota exceeded"})
    elif text == "count":
        for i in range(3000):
            say(session, f"{i}" + " " * 500, record=False)
            time.sleep(0.001)
    elif text == "sign in":
        return send(id=id, error={"code": -32000, "message": "Authentication required"})
    elif text == "wait":
        cancelled.clear()
        say(session, "waiting")
        cancelled.wait(20)
        reason = "cancelled"
    elif text in ("ask", "choose"):
        answers["perm"] = threading.Event(), {}
        options = [{"optionId": "yes", "name": "Allow", "kind": "allow_once"}, {"optionId": "no", "name": "Reject", "kind": "reject_once"}]
        if text == "choose":
            options.append({"optionId": "other", "name": "Another way", "kind": "allow_once"})
        send(id="perm", method="session/request_permission", params={"sessionId": session, "toolCall": {"toolCallId": "t1", "title": "rm"}, "options": options})
        answers["perm"][0].wait(20)
        say(session, json.dumps(answers["perm"][1]["result"]["outcome"]))
    elif text == "ask later":  # from something that goes on in the background
        say(session, "started")
        send(id=id, result={"stopReason": reason})
        answers["perm"] = threading.Event(), {}
        options = [{"optionId": "yes", "name": "Allow", "kind": "allow_once"}, {"optionId": "no", "name": "Reject", "kind": "reject_once"}]
        send(id="perm", method="session/request_permission", params={"sessionId": session, "toolCall": {"toolCallId": "t1", "title": "rm"}, "options": options})
        answers["perm"][0].wait(20)
        return say(session, json.dumps(answers["perm"][1]["result"]["outcome"]))
    elif text == "work":  # what agy sends for a to-do list, a command and an edit
        steps = [{"status": "in_progress", "title": "Look"}, {"status": "pending", "title": "Change"}]
        update(session, sessionUpdate="tool_call", toolCallId="s1", name="update_steps", status="completed", rawInput={"steps": steps})
        update(session, sessionUpdate="agent_thought_chunk", messageId="step-1", content={"type": "text", "text": "Hmm.\n\n"})
        call = {"toolCallId": "t2", "title": "cat a.txt", "kind": "execute", "rawInput": {"CommandLine": "cat a.txt"}}
        update(session, sessionUpdate="tool_call", status="pending", **call)
        answers["perm"] = threading.Event(), {}
        options = [{"optionId": "yes", "name": "Allow", "kind": "allow_once"}, {"optionId": "no", "name": "Deny", "kind": "reject_once"}]
        send(id="perm", method="session/request_permission", params={"sessionId": session, "toolCall": call, "options": options})
        answers["perm"][0].wait(20)
        output = "Command exited with code 0.\n\nCommand output:\none\r\n\x1b[31mtwo\r\n"
        update(session, sessionUpdate="tool_call_update", status="completed", rawOutput={"exit_code": 0},
               content=[{"type": "content", "content": {"type": "text", "text": output}}], **call)
        diff = {"type": "diff", "path": "/p/a.txt", "oldText": "one\ntwo\n", "newText": "one\n2\n"}
        update(session, sessionUpdate="tool_call", toolCallId="t3", title="File a.txt", kind="edit", status="completed", content=[diff])
        update(session, sessionUpdate="usage_update", used=79041, size=1048576)
        say(session, "All ")
        say(session, "done.")
    elif text == "long":  # titles that do not fit
        command = "cd some/folder &&\n  ./gradlew :app:testDebugUnitTest :core:jvmTest --continue --quiet"
        update(session, sessionUpdate="tool_call", toolCallId="t4", title=command, kind="execute", status="completed", rawOutput={"exit_code": 1})
        diff = {"type": "diff", "path": "/p/app/src/main/kotlin/app/yond/ui/ConversationActivity.kt", "oldText": "one\n", "newText": "2\n"}
        update(session, sessionUpdate="tool_call", toolCallId="t5", title="File", kind="edit", status="completed", content=[diff])
        say(session, "All done.")
    elif text == "look":  # what agy sends for pictures
        folder = state["sessions"][session]["cwd"]
        call = {"toolCallId": "t6", "name": "read_file", "title": "shot.png", "kind": "read", "locations": [{"path": f"{folder}/shot.png"}]}
        update(session, sessionUpdate="tool_call", status="completed", **call)
        say(session, f"See [the wide one](file://{folder}/a%20wide.png) and [one that is gone]({folder}/gone.png).\n\nDone.")
    else:
        for word in ("you ", "said ", text + (f" +{pictures}" if pictures else "")):
            say(session, word)
    send(id=id, result={"stopReason": reason})


save()
for line in sys.stdin:
    message = json.loads(line)
    id, method, params = message.get("id"), message.get("method"), message.get("params", {})
    session = params.get("sessionId")
    if method is None:
        event, holder = answers[id]
        holder.update(message)
        event.set()
    elif method == "initialize":
        send(id=id, result={"protocolVersion": 1, "agentCapabilities": {"loadSession": True, "_meta": {"antigravity": {}}}, "agentInfo": {"name": "fake claude" if CLAUDE else "fake", "version": "1"}})
    elif os.path.exists(PATH + ".hang"):
        os.remove(PATH + ".hang")
        time.sleep(60)
    elif method == "session/list":
        found = [{"sessionId": k, "cwd": v["cwd"], "title": v["title"], "updatedAt": "2026-01-01T00:00:00Z"} for k, v in state["sessions"].items()]
        send(id=id, result={"sessions": [s for s in found if params.get("cwd") in (None, s["cwd"])]})
    elif method == "session/new":
        session = ("c" if CLAUDE else "s") + f"{len(state['sessions']) + 1}"
        state["sessions"][session] = {"cwd": params["cwd"], "title": None, "history": [], "servers": params.get("mcpServers")}
        save()
        loaded.add(session)
        send(id=id, result={"sessionId": session, "modes": {"currentModeId": "default", "availableModes": []}, "configOptions": options(session)})
        update(session, sessionUpdate="available_commands_update", availableCommands=[])
    elif method == "quota/status":
        meters = [{"meterId": "five_hour", "usedPercent": 12.4, "resetsAt": "2999-01-01T00:00:00Z"}, {"meterId": "seven_day", "usedPercent": 88, "resetsAt": "2999-01-02T00:00:00Z"}]
        send(id=id, result={"pools": [{"poolId": "plan", "meters": meters}, {"poolId": "seven_day_opus", "meters": [{"meterId": "seven_day", "usedPercent": 1}]}]})
    elif method == "_session/read" and session in state["sessions"]:
        if session in loaded:
            send(id=id, error={"code": -32600, "message": "session_already_open"})
            continue
        said_there = json.load(open(PATH))["sessions"]  # as it is now, like the real one
        state["sessions"][session] = said_there[session]
        state["reads"] = state.get("reads", 0) + 1
        save()
        for kind, text in said_there[session]["history"]:
            update(session, sessionUpdate=kind, content={"type": "text", "text": text})
        send(id=id, result={})
    elif method == "session/close":
        loaded.discard(session)
        send(id=id, result={})
    elif session not in state["sessions"] or (method == "session/prompt" and session not in loaded):
        if id is not None:
            send(id=id, error={"code": -32002, "message": f"Session not found: {session}"})
    elif method in ("session/load", "session/resume"):
        loaded.add(session)
        state["sessions"][session]["servers"] = params.get("mcpServers")
        save()
        if method == "session/load":
            for kind, text in state["sessions"][session]["history"]:
                update(session, sessionUpdate=kind, content={"type": "text", "text": text})
            update(session, sessionUpdate="session_info_update", title=state["sessions"][session]["title"])
            time.sleep(0.1)
        send(id=id, result={"modes": {"currentModeId": "default", "availableModes": []}, "configOptions": options(session)})
    elif method == "session/prompt" and params["prompt"][0].get("text") == "/usage":
        state["usages"] = state.get("usages", 0) + 1
        save()
        say(session, USAGE.replace("ZONE", time.tzname[0]), record=False)
        send(id=id, result={"stopReason": "end_turn"})
    elif method == "session/prompt":
        state["sessions"][session]["title"] = "A title"
        update(session, sessionUpdate="session_info_update", title="A title")
        threading.Thread(target=turn, args=(id, session, described(params["prompt"])), daemon=True).start()
    elif method == "session/set_config_option":
        choices = [choice["value"] for option in options(session) if option["id"] == params["configId"] for choice in option["options"]]
        if params["value"] not in choices:
            send(id=id, error={"code": -32602, "message": "No such choice"})
            continue
        chosen.setdefault(session, {})[params["configId"]] = params["value"]
        update(session, sessionUpdate="current_mode_update", currentModeId="default")
        send(id=id, result={"configOptions": options(session)})
    elif method == "session/cancel":
        cancelled.set()
    else:
        send(id=id, result={})
