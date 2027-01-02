import asyncio
import json


def texts(updates, kind="agent_message_chunk"):
    return "".join(u["update"]["content"]["text"] for u in updates if u["update"]["sessionUpdate"] == kind)


def ended(phone, session, times=1):
    return phone.until(lambda p: sum(u["update"]["sessionUpdate"] == "_yond/turn_ended" for u in p.updates(session)) >= times)


async def new(phone, daemon):
    return (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]


async def test_a_turn(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        opened = await phone.call("_yond/session/subscribe", sessionId=session)
        assert opened["modes"]["currentModeId"] == "default" and opened["reset"] is False
        answer = await phone.prompt(session, "hello", messageId="m1")
        assert answer["result"]["stopReason"] == "end_turn"
        await ended(phone, session)

        updates = phone.updates(session)
        assert [u["_meta"]["seq"] for u in updates] == list(range(1, len(updates) + 1))
        assert updates[0]["update"] == {"sessionUpdate": "user_message_chunk", "messageId": "m1", "content": {"type": "text", "text": "hello"}}
        assert texts(updates) == "you said hello"
        assert updates[-1]["update"] == {"sessionUpdate": "_yond/turn_ended", "stopReason": "end_turn", "messageId": "m1"}

        [listed] = (await phone.call("session/list"))["sessions"]
        assert listed["title"] == "A title" and listed["cwd"] == str(daemon.project)
        assert listed["_meta"] == {"lastSeq": len(updates), "running": False, "pendingPermissions": 0, "agent": "fake", "model": "Gemini Neon", "thinking": "High"}


async def test_a_turn_outlives_the_connection_and_the_phone_catches_up(daemon):
    async with daemon.running():
        async with daemon.phone() as phone:
            session = await new(phone, daemon)
            await phone.call("_yond/session/subscribe", sessionId=session)
            phone.prompt(session, "wait")
            await phone.update(session, "agent_message_chunk")
            seen = phone.updates(session)[-1]["_meta"]["seq"]
        async with daemon.phone() as phone:
            opened = await phone.call("_yond/session/subscribe", sessionId=session, after=seen)
            assert opened["session"]["_meta"]["running"]
            await phone.call("session/cancel", sessionId=session)
            await ended(phone, session)
            assert [u["_meta"]["seq"] for u in phone.updates(session)] == [seen + 1]
            assert phone.updates(session)[0]["update"]["stopReason"] == "cancelled"


async def test_every_phone_sees_the_same(daemon):
    async with daemon.running(), daemon.phone() as one, daemon.phone() as two:
        session = await new(one, daemon)
        for phone in (one, two):
            await phone.call("_yond/session/subscribe", sessionId=session)
        await one.prompt(session, "hello")
        await ended(one, session)
        await ended(two, session)
        assert one.updates(session) == two.updates(session)


async def test_permission_is_asked_and_answered_once(daemon):
    async with daemon.running():
        async with daemon.phone() as phone:
            session = await new(phone, daemon)
            phone.prompt(session, "ask")
            await phone.until(lambda p: any(n["params"].get("session", {}).get("_meta", {}).get("pendingPermissions") for n in p.notes))
        # The question waits for whoever comes back.
        async with daemon.phone() as phone:
            await phone.call("_yond/session/subscribe", sessionId=session)
            asked = await phone.update(session, "_yond/permission_requested")
            assert asked["toolCall"]["title"] == "rm"
            answer = {"sessionId": session, "requestId": asked["requestId"]}
            assert (await phone.error("_yond/permission/answer", **answer, optionId="maybe"))["code"] == -32602
            await phone.call("_yond/permission/answer", **answer, optionId="yes")
            assert (await phone.error("_yond/permission/answer", **answer, optionId="no"))["code"] == -32002
            await ended(phone, session)
            assert json.loads(texts(phone.updates(session))) == {"outcome": "selected", "optionId": "yes"}


async def test_cancelling_withdraws_the_question(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        await phone.call("_yond/session/subscribe", sessionId=session)
        phone.prompt(session, "ask")
        await phone.update(session, "_yond/permission_requested")
        await phone.call("session/cancel", sessionId=session)
        assert (await phone.update(session, "_yond/permission_resolved"))["outcome"] == {"outcome": "cancelled"}


async def test_the_agent_is_restarted_after_a_crash(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        await phone.call("_yond/session/subscribe", sessionId=session)
        assert (await phone.prompt(session, "crash"))["result"]["stopReason"] == "interrupted"
        assert (await phone.update(session, "_yond/turn_ended"))["stopReason"] == "interrupted"
        # The session goes on in the new process, without its history being recorded twice.
        assert (await phone.prompt(session, "hello"))["result"]["stopReason"] == "end_turn"
        await ended(phone, session, times=2)
        assert texts(phone.updates(session)) == "about to crashyou said hello"
        assert daemon.starts() == 2


async def test_a_hanging_agent_is_replaced(daemon):
    async with daemon.running(ping_interval=0.05, ping_timeout=0.1), daemon.phone() as phone:
        await new(phone, daemon)
        daemon.state.with_name("agent.json.hang").touch()
        await phone.until(lambda p: [n["params"]["ready"] for n in p.notes if n["method"] == "_yond/agent"][-2:] == [False, True])
        assert daemon.starts() == 2


async def test_an_agent_that_cannot_start(daemon):
    async with daemon.running(command=["/nonexistent/agent"], ready_timeout=0.1), daemon.phone() as phone:
        assert (await phone.call("initialize"))["_meta"]["agent"] == {"ready": False}
        assert (await phone.call("session/list"))["sessions"] == []
        assert (await phone.error("session/new", cwd=str(daemon.project)))["code"] == -32010


async def test_history_is_readable_while_the_agent_is_down(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        await phone.prompt(session, "hello")
    async with daemon.running(command=["/nonexistent/agent"], ready_timeout=0.1), daemon.phone() as phone:
        await phone.call("_yond/session/subscribe", sessionId=session)
        await ended(phone, session)
        assert texts(phone.updates(session)) == "you said hello"


async def test_sessions_from_elsewhere_are_imported(daemon):
    history = [["user_message_chunk", "hi"], ["agent_message_chunk", "hello there"]]
    daemon.state.write_text(json.dumps({"starts": 0, "sessions": {"old": {"cwd": "/x", "title": "Old", "history": history}}}))
    async with daemon.running(), daemon.phone() as phone, daemon.phone() as other:
        while not daemon.hub.agent.ready:
            await asyncio.sleep(0.01)
        assert [s["title"] for s in (await phone.call("session/list"))["sessions"]] == ["Old"]
        await asyncio.gather(*(p.call("_yond/session/subscribe", sessionId="old") for p in (phone, other)))
        await phone.prompt("old", "more")
        await ended(phone, "old")
        assert texts(phone.updates("old"), "user_message_chunk") == "himore"
        assert texts(phone.updates("old")) == "hello thereyou said more"


async def test_a_turn_cut_off_with_the_daemon_is_marked(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        await phone.prompt(session, "hello")
        daemon.store.update_session(session, open_turns=1)  # as after a power cut
    async with daemon.running(), daemon.phone() as phone:
        opened = await phone.call("_yond/session/subscribe", sessionId=session)
        assert not opened["session"]["_meta"]["running"]
        await ended(phone, session, times=2)
        assert phone.updates(session)[-1]["update"]["stopReason"] == "interrupted"


async def test_stopping_the_daemon_ends_running_turns(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        await phone.call("_yond/session/subscribe", sessionId=session)
        phone.prompt(session, "wait")
        await phone.update(session, "agent_message_chunk")
    async with daemon.running():
        events = [json.loads(e["data"]) for e in daemon.store.events(session, 0, 100)]
        assert [e["stopReason"] for e in events if e["sessionUpdate"] == "_yond/turn_ended"] == ["interrupted"]


async def test_deleting(daemon):
    async with daemon.running(), daemon.phone() as phone, daemon.phone() as other:
        session = await new(phone, daemon)
        await phone.prompt(session, "hello")
        await phone.call("_yond/session/delete", sessionId=session)
        await other.until(lambda p: any(n["method"] == "_yond/session/deleted" for n in p.notes))
        assert (await phone.call("session/list"))["sessions"] == []  # though the agent still lists it
        assert daemon.store.events(session, 0, 10) == []
        assert (await phone.error("_yond/session/subscribe", sessionId=session))["code"] == -32002


async def test_deleting_during_a_turn(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        await phone.call("_yond/session/subscribe", sessionId=session)
        turn = phone.prompt(session, "wait")
        await phone.update(session, "agent_message_chunk")
        await phone.call("_yond/session/delete", sessionId=session)
        await turn
        assert daemon.store.events(session, 0, 10) == []


async def test_a_phone_with_impossible_history_starts_over(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        await phone.prompt(session, "hello")
        assert (await phone.call("_yond/session/subscribe", sessionId=session, after=999))["reset"] is True
        await ended(phone, session)
        assert phone.updates(session)[0]["_meta"]["seq"] == 1


async def test_errors(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        await phone.call("_yond/session/subscribe", sessionId=session)
        assert (await phone.prompt(session, "fail"))["result"]["error"]["message"] == "quota exceeded"
        assert (await phone.update(session, "_yond/turn_ended"))["error"]["message"] == "quota exceeded"
        assert (await phone.error("session/new", cwd="/nonexistent"))["code"] == -32602
        assert (await phone.error("session/new"))["code"] == -32602
        assert (await phone.error("session/prompt", sessionId="nope", prompt=[]))["code"] == -32002
        assert (await phone.error("fs/read_text_file"))["code"] == -32601


def settings(answer):
    return {option["id"]: option["currentValue"] for option in answer["configOptions"]}


async def test_settings(daemon):
    async with daemon.running(), daemon.phone() as phone:
        started = await phone.call("session/new", cwd=str(daemon.project))
        session = started["session"]["sessionId"]
        assert settings(started) == {"model": "gemini-4-neon", "thought_level": "high", "mode": "accept-edits"}
        answer = await phone.call("session/set_config_option", sessionId=session, configId="mode", value="default")
        assert settings(answer)["mode"] == "default"
        await phone.call("session/set_config_option", sessionId=session, configId="thought_level", value="high")
        await phone.call("session/set_config_option", sessionId=session, configId="mode", value="accept-edits")
        answer = await phone.call("session/set_config_option", sessionId=session, configId="model", value="claude")
        now = {"model": "claude", "thought_level": "low", "mode": "accept-edits"}
        now_all = now | {"_yond/accept_all": "off", "_yond/coalesce": "on"}
        assert settings(answer) == now_all == settings(await phone.call("_yond/session/options", sessionId=session))
        assert (await phone.error("session/set_config_option", sessionId=session, configId="thought_level", value="high"))["message"] == "No such choice"
        changed = [n["params"]["session"]["_meta"] for n in phone.notes if n["method"] == "_yond/session/changed"][-1]
        assert (changed["model"], changed["thinking"]) == ("Claude", "Low")

        # The agent restarts, and has forgotten them.
        await phone.prompt(session, "crash")
        assert settings(await phone.call("_yond/session/options", sessionId=session)) == now_all
        await phone.until(lambda p: daemon.hub.agent.ready)
        await phone.prompt(session, "hello")
        assert settings(await phone.call("_yond/session/subscribe", sessionId=session)) == now
        sent = await daemon.hub.agent.request("session/resume", {"sessionId": session, "cwd": str(daemon.project)})
        assert settings(sent) == now  # the agent's own view

        # It is read anew after a terminal had it.
        daemon.hub._mark = lambda id: "new"
        await phone.call("_yond/session/refresh", sessionId=session)
        assert settings(await phone.call("_yond/session/options", sessionId=session)) == now_all
        kinds = {json.loads(event["data"])["sessionUpdate"] for event in daemon.store.events(session, 0, -1)}
        assert "current_mode_update" not in kinds


async def test_accepting_all(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        other = await new(phone, daemon)
        option = "_yond/accept_all"

        async def switch(value):
            return settings(await phone.call("session/set_config_option", sessionId=session, configId=option, value=value))[option]

        def asked(which):
            return sum("permission_requested" in event["data"] for event in daemon.store.events(which, 0, -1))

        assert settings(await phone.call("_yond/session/options", sessionId=session))[option] == "off"
        waiting = phone.prompt(session, "ask")
        await phone.until(lambda p: asked(session) == 1)
        assert await switch("on") == "on"  # which answers that one too
        await waiting
        await phone.prompt(session, "ask")
        said = [json.loads(event["data"]) for event in daemon.store.events(session, 0, -1)]
        assert sum('"yes"' in each["content"]["text"] for each in said if each["sessionUpdate"] == "agent_message_chunk") == 2
        assert asked(session) == 1

        # It is for the user to choose, and other sessions are as they were.
        for which, text in ((session, "choose"), (other, "ask")):
            before = asked(which)
            running = phone.prompt(which, text)
            await phone.until(lambda p, which=which, before=before: asked(which) == before + 1)
            await phone.call("session/cancel", sessionId=which)
            await running

        assert await switch("off") == "off"
        running = phone.prompt(session, "ask")
        await phone.until(lambda p: asked(session) == 3)
        await phone.call("session/cancel", sessionId=session)
        await running
        assert (await phone.error("session/set_config_option", sessionId=session, configId=option, value="x"))["code"] == -32602


async def test_settings_of_sessions_from_elsewhere(daemon):
    old = {"cwd": str(daemon.project), "title": "Old", "history": [["user_message_chunk", "hi"]]}
    daemon.state.write_text(json.dumps({"starts": 0, "sessions": {"old": old}}))
    async with daemon.running(), daemon.phone() as phone:
        while not (await phone.call("session/list"))["sessions"]:
            await asyncio.sleep(0.01)
        assert settings(await phone.call("_yond/session/options", sessionId="old"))["mode"] == "default"  # as it was


async def test_a_prompt_sent_twice_runs_once(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        both = [phone.prompt(session, "hello", messageId="m1"), phone.prompt(session, "hello", messageId="m1")]
        assert [(await answer)["result"] for answer in both] == [{"stopReason": "end_turn"}, {}]
        await phone.call("session/cancel", sessionId=session)
        await phone.prompt(session, "bye", messageId="m2")
        texts = [json.loads(e["data"]) for e in daemon.store.events(session, 0, 100)]
        assert [t["content"]["text"] for t in texts if t["sessionUpdate"] == "user_message_chunk"] == ["hello", "bye"]


async def test_renaming(daemon):
    async with daemon.running(), daemon.phone() as phone, daemon.phone() as other:
        session = await new(phone, daemon)
        renamed = await phone.call("_yond/session/rename", sessionId=session, title="  My\nthread  ")
        assert renamed["session"]["title"] == "My thread"
        await other.until(lambda p: any(n["method"] == "_yond/session/changed" and n["params"]["session"]["title"] == "My thread" for n in p.notes))
        # Agent's session_info_update and session/list do not overwrite a custom title.
        await phone.prompt(session, "hello")
        [listed] = (await phone.call("session/list"))["sessions"]
        assert listed["title"] == "My thread"
        assert (await phone.error("_yond/session/rename", sessionId=session, title="   "))["code"] == -32602
        assert (await phone.error("_yond/session/rename", sessionId="nope", title="x"))["code"] == -32002
    # Survives daemon restart.
    async with daemon.running(), daemon.phone() as phone:
        [listed] = (await phone.call("session/list"))["sessions"]
        assert listed["title"] == "My thread"


async def test_pending_and_processed_messages(daemon):
    async with daemon.running(), daemon.phone() as phone:
        session = await new(phone, daemon)
        await phone.call("_yond/session/subscribe", sessionId=session)
        first = phone.prompt(session, "wait", messageId="m1")
        await phone.update(session, "agent_message_chunk")
        [listed] = (await phone.call("session/list"))["sessions"]
        assert listed["_meta"]["pendingMessages"] == ["m1"]
        # Second message sent while the first is still running finishes on its own.
        assert (await phone.prompt(session, "hello", messageId="m2"))["result"]["stopReason"] == "end_turn"
        await ended(phone, session, times=1)
        first_end = [u["update"] for u in phone.updates(session) if u["update"]["sessionUpdate"] == "_yond/turn_ended"][0]
        assert first_end == {"sessionUpdate": "_yond/turn_ended", "stopReason": "end_turn", "messageId": "m2"}
        [listed] = (await phone.call("session/list"))["sessions"]
        assert listed["_meta"]["pendingMessages"] == ["m1"]
        await phone.call("session/cancel", sessionId=session)
        await first
        await ended(phone, session, times=2)
        second_end = [u["update"] for u in phone.updates(session) if u["update"]["sessionUpdate"] == "_yond/turn_ended"][1]
        assert second_end == {"sessionUpdate": "_yond/turn_ended", "stopReason": "cancelled", "messageId": "m1"}
        [listed] = (await phone.call("session/list"))["sessions"]
        assert "pendingMessages" not in listed["_meta"]
