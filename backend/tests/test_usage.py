import json
from datetime import datetime

from yondd import usage
from yondd.hub import _model


async def test_usage(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = (await phone.call("session/new", cwd=str(daemon.project)))["session"]
        id = session["sessionId"]
        assert (session["_meta"]["model"], session["_meta"]["thinking"]) == ("Gemini Neon", "High")
        for _ in range(2):  # the second time from memory
            short, week = sorted((await phone.call("_yond/usage", sessionId=id))["limits"], key=lambda limit: limit["kind"])
        assert (short["kind"], short["remaining"], week["kind"], week["remaining"]) == ("session", 95, "week", 10)
        assert datetime.fromisoformat(week["resetsAt"]).astimezone().strftime("%m-%d %H:%M") == "01-03 12:41"
        assert json.loads(daemon.state.read_text())["usages"] == 1
        await phone.prompt(id, "hello")
        await phone.call("_yond/usage", sessionId=id)
        assert json.loads(daemon.state.read_text())["usages"] == 2
        assert [each["sessionId"] for each in (await phone.call("session/list"))["sessions"]] == [id]
    async with daemon.running(), daemon.phone() as phone:  # goes on in the same session
        await phone.call("_yond/usage", sessionId=id)
        assert len(json.loads(daemon.state.read_text())["sessions"]) == 2
        assert [each["sessionId"] for each in (await phone.call("session/list"))["sessions"]] == [id]


def test_other_answers():
    assert usage.parse("Not signed in") == {}
    groups = usage.parse("- **Claude and GPT models**\n  - Weekly Limit Remaining: 7% (resets 2027-01-03 12:41 XYZ)\n  - Else Remaining: 1%")
    assert usage.of_model(groups, "claude-opus-5-5") == [{"kind": "week", "remaining": 7, "resetsAt": None}]
    assert usage.of_model(groups, "gemini-4-neon") == []


def test_models():
    assert _model({}) == (None, None, None)
    assert _model({"models": {"currentModelId": "a-b", "availableModels": [{"modelId": "a-b", "name": "A (B)"}]}}) == ("A (B)", "a-b", None)


async def test_usage_during_a_turn(daemon):
    async with daemon.running(), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        for _ in range(40):
            turn = phone.prompt(id, "hello", timeout=5)
            assert len((await phone.call("_yond/usage", sessionId=id))["limits"]) == 2
            assert (await turn)["result"]["stopReason"] == "end_turn"
