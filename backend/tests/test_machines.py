"""Cloud machines for the agents, with a Google that is not one."""

import asyncio
import json
import os
import shutil
import subprocess
import sys
import time
from contextlib import asynccontextmanager

import pytest
from conftest import FAKE_AGENT, Daemon
from test_handover import Yondd
from test_web import http_request

from yondd import machines as machines_mod
from yondd import server
from yondd.agents import Profile
from yondd.hub import Hub
from yondd.machines import APPROVED_NOTE, READY_NOTE, Config, is_ours
from yondd.machines import Machines as MachineManager
from yondd.sandbox import ConfigError
from yondd.store import Store
from yondd.web import start_web_server

GCLOUD = '''#!/usr/bin/python3
import json, os, sys, time
there = os.environ["FAKE_CLOUD"]
args = sys.argv[1:]
with open(there + "/log", "a") as log:
    log.write(json.dumps(args) + "\\n")
what, name = args[2], args[3]
if args[1] == "images" and what == "list":
    images_file = there + "/images.json"
    print(open(images_file).read() if os.path.exists(images_file) else "[]")
    sys.exit(0)
file = f"{there}/{name}.machine"
if what == "create":
    if os.path.exists(there + "/full"):
        open(file, "w").close()  # it may be there although they say it failed
        sys.exit("ERROR: ZONE_RESOURCE_POOL_EXHAUSTED")
    time.sleep(0.3)
    open(file, "w").close()
    print("[]")
elif what == "describe":
    print(json.dumps({"networkInterfaces": [{"accessConfigs": [{"natIP": "192.0.2.7"}]}]}))
elif what == "get-guest-attributes":
    print(json.dumps([{"namespace": "hostkeys", "key": "ssh-ed25519", "value": "AAAAhost"}]))
elif what == "delete":
    if not os.path.exists(file):
        sys.exit(f"ERROR: The resource '{name}' was not found")
    os.remove(file)
elif what == "list":
    print(json.dumps([{"name": each[:-8], "zone": "https://x/zones/zone-a", "machineType": "x/big-1", "status": "RUNNING", "creationTimestamp": "2026-12-31T20:30:15.123-08:00"}
                      for each in os.listdir(there) if each.endswith(".machine")]))
'''
OTHER = '#!/bin/sh\necho "$(basename "$0") $*" >> "$FAKE_CLOUD/log"\n'
CONFIG = '''
[machines]
project = "a-project"
ssh_agent = "/run/keys.sock"
hours = 2
max_hours = 4
types.intel = { machine = "big-1", zone = "zone-a", about = "Fast" }
'''


class Cloud:
    def __init__(self, path):
        self.path = path
        path.mkdir()
        (path / "bin").mkdir()
        for name, text in (("gcloud", GCLOUD), ("ssh", OTHER), ("ssh-add", OTHER)):
            (path / "bin" / name).write_text(text)
            (path / "bin" / name).chmod(0o755)

    def machines(self):
        return [each.name.removesuffix(".machine") for each in self.path.glob("*.machine")]

    def log(self):
        return (self.path / "log").read_text() if (self.path / "log").exists() else ""

    async def until(self, condition):
        async with asyncio.timeout(15):
            while not condition():
                await asyncio.sleep(0.02)


@pytest.fixture
def cloud(tmp_path, monkeypatch):
    cloud = Cloud(tmp_path / "cloud")
    monkeypatch.setenv("PATH", f"{cloud.path}/bin:{os.environ['PATH']}")
    monkeypatch.setenv("FAKE_CLOUD", str(cloud.path))
    return cloud


class Machines(Yondd):
    """The real daemon; we do what an agent would with the tools it is given."""

    async def conversation(self, phone):
        id = (await phone.call("session/new", cwd=str(self.path / "prj")))["session"]["sessionId"]
        await phone.call("_yond/session/subscribe", sessionId=id)
        return id

    async def message(self, id, message, **headers):
        given = json.loads(self.state.read_text())["sessions"][id]["servers"][0]
        assert given["type"] == "http"
        host, path = given["url"].removeprefix("http://").split("/", 1)
        headers = {each["name"]: each["value"] for each in given["headers"]} | headers
        status, _, body = await http_request(int(host.split(":")[1]), "POST", "/" + path, body={"jsonrpc": "2.0"} | message, headers=headers)
        return status, json.loads(body) if body else None

    async def tool(self, id, name, **arguments):
        _, answer = await self.message(id, {"id": 1, "method": "tools/call", "params": {"name": name, "arguments": arguments}})
        result = answer["result"]
        return ("! " if result["isError"] else "") + result["content"][0]["text"]


@asynccontextmanager
async def running(path, config=CONFIG):
    """With [machines] in its configuration."""
    yondd = Machines(path, True, config)
    try:
        await yondd.says("listening on")
        yield yondd
    finally:
        yondd.process.terminate()
        yondd.process.wait(10)


needs_bwrap = pytest.mark.skipif(not shutil.which("bwrap"), reason="needs bubblewrap")


@asynccontextmanager
async def running_hub(tmp_path, monkeypatch, *, root=None, **extra_config):
    """Hub + Machines + WebServer in-process, without bubblewrap."""
    monkeypatch.setenv("FAKE_AGENT_STATE", str(tmp_path / "agent.json"))
    config = Config.parse(
        {
            "project": "a-project",
            "ssh_agent": "/run/keys.sock",
            "hours": 2,
            "max_hours": 4,
            "types": {"intel": {"machine": "big-1", "zone": "zone-a", "about": "Fast"}},
            **extra_config,
        },
        root=root,
    )
    data = tmp_path / "data"
    data.mkdir(parents=True, exist_ok=True)
    daemon = Daemon(tmp_path)
    first = Profile("agy", None, FAKE_AGENT, new={"mode": "accept-edits"})
    store = Store(data / "yondd.db")
    hub = Hub(store, [first], first_backoff=0.01, ready_timeout=5)
    hub.machines = MachineManager(config, store, data, hub._ask_about_machine, hub._wake_for_machine)
    listening = await server.start_server(hub, "127.0.0.1", 0, None)
    web = await start_web_server(hub, 0)
    daemon.store, daemon.hub = store, hub
    daemon.url = f"ws://127.0.0.1:{listening.sockets[0].getsockname()[1]}"
    task = asyncio.create_task(hub.run())
    try:
        yield daemon, hub
    finally:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        for each in (web, listening):
            each.close()
            await each.wait_closed()
        store.db.close()


async def call_tool(hub, session, name, **arguments):
    answer = await hub.machines.answer({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": arguments}}, session)
    result = answer["result"]
    return ("! " if result["isError"] else "") + result["content"][0]["text"]


def user_texts(phone, session):
    return [u["update"]["content"]["text"] for u in phone.updates(session) if u["update"]["sessionUpdate"] == "user_message_chunk"]


def machine_notes(phone, session):
    updates = [u["update"] for u in phone.updates(session)]
    return [
        u["content"][0]["content"]["text"] for u in updates if u["sessionUpdate"] == "tool_call" and u["title"].startswith("Cloud machine ")
    ]


@needs_bwrap
async def test_a_machine(tmp_path, cloud):
    (cloud.path / "yond-old.machine").touch()
    async with running(tmp_path) as yondd, yondd.phone() as phone:
        await cloud.until(lambda: not cloud.machines())  # forgotten by somebody before us
        id, other = await yondd.conversation(phone), await yondd.conversation(phone)
        assert (await yondd.message(id, {"id": 1, "method": "tools/list"}, Authorization="Bearer wrong"))[0] == 401
        assert (await yondd.message(id, {"id": 1, "method": "tools/list"}, Origin="http://evil.example"))[0] == 403
        assert (await yondd.message(id, {"method": "notifications/initialized"}))[0] == 202
        _, hello = await yondd.message(id, {"id": 1, "method": "initialize", "params": {"protocolVersion": "2025-03-26"}})
        assert hello["result"]["protocolVersion"] == "2025-03-26" and "delete" in hello["result"]["instructions"]
        _, listed = await yondd.message(id, {"id": 1, "method": "tools/list"})
        assert [each["name"] for each in listed["result"]["tools"]] == ["list_machine_types", "start_machine", "machine_status", "delete_machine"]
        assert "intel: big-1 in zone-a. Fast" in await yondd.tool(id, "list_machine_types")
        for wrong in ({"type": "--zone=x"}, {"type": "intel", "hours": 5}, {"type": "intel", "hours": "1"}, {"type": "intel", "hours": 1, "reason": " "}):
            assert (await yondd.tool(id, "start_machine", **{"reason": "x"} | wrong)).startswith("! ")

        await phone.call("session/set_config_option", sessionId=id, configId="_yond/accept_all", value="on")  # which must not matter
        starting = asyncio.create_task(yondd.tool(id, "start_machine", type="intel", hours=1, reason="to\nmeasure"))
        asked = await phone.update(id, "_yond/permission_requested")
        assert asked["toolCall"]["title"] == "Start a cloud machine for up to 1 hour: intel (big-1). to measure"
        await phone.call("session/set_config_option", sessionId=id, configId="_yond/accept_all", value="on")
        assert "only one machine" in await yondd.tool(other, "start_machine", type="intel", reason="x")
        assert "create" not in cloud.log() and not starting.done()
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
        told = await starting
        assert "HostName 192.0.2.7" in told and "echo %H ssh-ed25519 AAAAhost" in told and "PRIVATE" not in told
        created = next(json.loads(line) for line in cloud.log().splitlines() if '"create"' in line)
        assert {"--max-run-duration=3600s", "--instance-termination-action=DELETE", "--no-service-account", "--no-scopes", "--project=a-project"} <= set(created)
        assert "ssh-add -q -t " in cloud.log() and "-h agent@192.0.2.7" in cloud.log()

        assert "192.0.2.7" not in await yondd.tool(other, "machine_status")
        assert (await yondd.tool(other, "delete_machine")).startswith("! ") and cloud.machines()
        assert "as you asked" in await yondd.tool(id, "delete_machine")
        assert not cloud.machines() and not list((yondd.path / "data").glob("machine-*"))


@needs_bwrap
async def test_no(tmp_path, cloud):
    async with running(tmp_path) as yondd, yondd.phone() as phone:
        id = await yondd.conversation(phone)
        starting = asyncio.create_task(yondd.tool(id, "start_machine", type="intel", reason="x"))
        asked = await phone.update(id, "_yond/permission_requested")
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="no")
        assert "did not agree" in await starting and '"create"' not in cloud.log()

        (cloud.path / "full").touch()
        phone.notes.clear()
        starting = asyncio.create_task(yondd.tool(id, "start_machine", type="intel", reason="x"))
        asked = await phone.update(id, "_yond/permission_requested")
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
        assert "EXHAUSTED" in await starting and not cloud.machines()


@needs_bwrap
async def test_another_yondd(tmp_path, cloud):
    """It goes on with the question and the machine, and the agent can go on too."""
    async with running(tmp_path) as yondd:
        async with yondd.phone() as phone:
            id = await yondd.conversation(phone)
            starting = asyncio.create_task(yondd.tool(id, "start_machine", type="intel", reason="x"))
            asked = await phone.update(id, "_yond/permission_requested")
        await yondd.reload()
        assert "has not answered yet" in await starting
        async with yondd.phone() as phone:
            await phone.call("_yond/session/subscribe", sessionId=id)
            waiting = asyncio.create_task(yondd.tool(id, "machine_status"))
            await asyncio.sleep(0.2)
            await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
            await cloud.until(lambda: '"create"' in cloud.log())
            await yondd.reload(2)  # while it is being started
            await waiting
            assert "is ready" in await yondd.tool(id, "machine_status")
            assert cloud.log().count('"create"') == 1
        async with yondd.phone() as phone:
            await phone.call("_yond/session/delete", sessionId=id)
            await cloud.until(lambda: not cloud.machines())


@needs_bwrap
async def test_its_time_is_up(tmp_path, cloud):
    """Also if yondd was off meanwhile."""
    (tmp_path / "data").mkdir()
    store = Store(tmp_path / "data/yondd.db")
    state = {"session": "s1", "kind": "intel", "machine": "big-1", "zone": "zone-a", "hours": 1, "name": "yond-x", "status": "ready"}
    store.set_meta("machine", json.dumps(state | {"address": "192.0.2.7", "host_key": "k", "until": time.time() + 1.5}))
    store.db.close()
    (cloud.path / "yond-x.machine").touch()
    async with running(tmp_path):
        await asyncio.sleep(0.3)
        assert cloud.machines()
        await cloud.until(lambda: not cloud.machines())


def test_whose_question():
    assert is_ours({"name": "call_mcp_tool", "rawInput": {"ServerName": "yond-machines"}})
    assert is_ours({"name": "call_mcp_tool", "rawInput": {"ServerName": "yond-machines_acc48cc4"}})
    assert is_ours({"_meta": {"claudeCode": {"toolName": "mcp__yond-machines__start_machine"}}})
    for other in ({}, {"name": "run", "rawInput": {"ServerName": "yond-machines"}}, {"name": "call_mcp_tool", "rawInput": None},
                  {"name": "call_mcp_tool", "rawInput": {"ServerName": "yond-machines_"}},
                  {"name": "call_mcp_tool", "rawInput": {"ServerName": "yond-machines-other"}},
                  {"name": "call_mcp_tool", "rawInput": {"ServerName": "yond-machines_xyz"}},
                  {"title": "mcp__yond-machines__x"}, {"_meta": {"claudeCode": {"toolName": "Bash"}}}):  # fmt: skip
        assert not is_ours(other)


async def test_wakes_idle_session_after_approval(tmp_path, cloud, monkeypatch):
    """If the agent stopped waiting before the user approved, approving wakes it, and ready wakes it if it did not poll."""
    monkeypatch.setattr(machines_mod, "WAIT", 0.05)
    async with running_hub(tmp_path, monkeypatch) as (daemon, hub), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        await phone.call("_yond/session/subscribe", sessionId=id)
        assert "has not answered yet" in await call_tool(hub, id, "start_machine", type="intel", hours=1, reason="bench")
        asked = await phone.update(id, "_yond/permission_requested")
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
        await phone.until(lambda p: APPROVED_NOTE in machine_notes(p, id))
        await phone.until(lambda p: READY_NOTE in machine_notes(p, id))
        await phone.until(lambda p: sum(u["update"]["sessionUpdate"] == "_yond/turn_ended" for u in p.updates(id)) == 2)
        assert "is ready" in await call_tool(hub, id, "machine_status")
        assert machine_notes(phone, id) == [APPROVED_NOTE, READY_NOTE] and user_texts(phone, id) == []
        assert "as you asked" in await call_tool(hub, id, "delete_machine")
        assert not cloud.machines()


async def test_no_wake_while_waiting_or_denied(tmp_path, cloud, monkeypatch):
    """No extra prompt is sent when the agent is still waiting for the tool call, or when the user says no."""
    async with running_hub(tmp_path, monkeypatch) as (daemon, hub), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        await phone.call("_yond/session/subscribe", sessionId=id)
        starting = asyncio.create_task(call_tool(hub, id, "start_machine", type="intel", hours=1, reason="bench"))
        asked = await phone.update(id, "_yond/permission_requested")
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
        assert "is ready" in await starting
        assert user_texts(phone, id) == []
        await phone.prompt(id, "hi")
        await asyncio.sleep(0.05)
        assert user_texts(phone, id) == ["hi"]
        assert "as you asked" in await call_tool(hub, id, "delete_machine")

        monkeypatch.setattr(machines_mod, "WAIT", 0.05)
        phone.notes.clear()
        assert "has not answered yet" in await call_tool(hub, id, "start_machine", type="intel", hours=1, reason="bench")
        asked = await phone.update(id, "_yond/permission_requested")
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="no")
        await cloud.until(lambda: hub.machines.status == "ended")
        await asyncio.sleep(0.05)
        assert user_texts(phone, id) == []


async def test_wakes_on_turn_end_if_ready_meanwhile(tmp_path, cloud, monkeypatch):
    """If the machine becomes ready during a turn that ends without reading it, end_turn wakes the agent (cancel does not)."""
    monkeypatch.setattr(machines_mod, "WAIT", 0.05)
    async with running_hub(tmp_path, monkeypatch) as (daemon, hub), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        await phone.call("_yond/session/subscribe", sessionId=id)
        waiting_turn = phone.prompt(id, "wait")
        await phone.update(id, "agent_message_chunk")
        assert "has not answered yet" in await call_tool(hub, id, "start_machine", type="intel", hours=1, reason="bench")
        asked = await phone.update(id, "_yond/permission_requested")
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
        await cloud.until(lambda: hub.machines.status == "ready")
        assert user_texts(phone, id) == ["wait"]
        await phone.call("session/cancel", sessionId=id)
        await waiting_turn
        await asyncio.sleep(0.05)
        assert user_texts(phone, id) == ["wait"]
        await phone.prompt(id, "hi")
        await phone.until(lambda p: READY_NOTE in machine_notes(p, id))
        await phone.until(lambda p: sum(u["update"]["sessionUpdate"] == "_yond/turn_ended" for u in p.updates(id)) == 3)
        assert user_texts(phone, id) == ["wait", "hi"] and machine_notes(phone, id) == [READY_NOTE]
        assert "as you asked" in await call_tool(hub, id, "delete_machine")


async def test_wakes_idle_session_when_creation_fails(tmp_path, cloud, monkeypatch):
    monkeypatch.setattr(machines_mod, "WAIT", 0.05)
    (cloud.path / "full").touch()
    async with running_hub(tmp_path, monkeypatch) as (daemon, hub), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        await phone.call("_yond/session/subscribe", sessionId=id)
        assert "has not answered yet" in await call_tool(hub, id, "start_machine", type="intel", hours=1, reason="bench")
        asked = await phone.update(id, "_yond/permission_requested")
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
        await phone.until(lambda p: any("EXHAUSTED" in text for text in machine_notes(p, id)))
        assert user_texts(phone, id) == []
        assert not cloud.machines()


async def test_notes_in_the_history(tmp_path, cloud, monkeypatch):
    """Neither what the agent repeats of our notes, nor what we have stored of them before, looks like the user's."""
    said = lambda text: {"sessionUpdate": "user_message_chunk", "content": {"type": "text", "text": text}}  # noqa: E731
    async with running_hub(tmp_path, monkeypatch) as (daemon, hub), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        kinds = lambda: [json.loads(event["data"])["sessionUpdate"] for event in hub.store.events(id, 0, -1)]  # noqa: E731
        for text in (APPROVED_NOTE, "hi", APPROVED_NOTE):
            hub._on_update(id, said(text))
        assert kinds() == ["tool_call", "user_message_chunk", "tool_call"]

        hub.store.clear_events(id)
        for text in (APPROVED_NOTE, "hi", APPROVED_NOTE):
            hub.store.append(id, said(text))
        hub.store.set_meta("machine_notes", "")
        hub._migrate_machine_notes()
        assert kinds() == ["_yond/history_replaced", "tool_call", "user_message_chunk", "tool_call"]
        ids = [json.loads(event["data"]).get("toolCallId") for event in hub.store.events(id, 0, -1)]
        assert ids[1] and ids[3] and ids[1] != ids[3]


async def test_forget_while_creating(tmp_path, cloud, monkeypatch):
    """Deleting a conversation while its machine is being created still deletes the machine right away."""
    monkeypatch.setattr(machines_mod, "WAIT", 0.05)
    async with running_hub(tmp_path, monkeypatch) as (daemon, hub), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        await phone.call("_yond/session/subscribe", sessionId=id)
        assert "has not answered yet" in await call_tool(hub, id, "start_machine", type="intel", hours=1, reason="bench")
        asked = await phone.update(id, "_yond/permission_requested")
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
        await cloud.until(lambda: '"create"' in cloud.log())
        await phone.call("_yond/session/delete", sessionId=id)
        await cloud.until(lambda: hub.machines.status == "ended" and not cloud.machines())
        assert '"describe"' not in cloud.log() and '"get-guest-attributes"' not in cloud.log()


def test_configuration():
    good = {"project": "p", "ssh_agent": "/s", "types": {"a": {"machine": "m", "zone": "z"}}}
    assert Config.parse(dict(good)).kinds["a"].disk == 50
    parsed = Config.parse(
        dict(good)
        | {
            "allow_project_images": True,
            "images": {
                "cuda": {"image": "cuda-v1", "disk": 120, "about": "CUDA"},
                "dl": {"image_family": "pytorch-gpu", "image_project": "deeplearning-platform-release"},
            },
        }
    )
    assert parsed.allow_project_images and parsed.images["cuda"].disk == 120 and parsed.images["dl"].image_family == "pytorch-gpu"
    for bad in (
        {"project": "--x"},
        {"ssh_agent": "s"},
        {"hours": 9},
        {"more": 1},
        {"types": {}},
        {"types": {"a": {"machine": "m --x", "zone": "z"}}},
        {"allow_project_images": "yes"},
        {"images": {"a": {}}},
        {"images": {"a": {"image": "x", "image_family": "y"}}},
        {"images": {"a": {"image": "--bad"}}},
        {"images": {"a": {"image": "x", "image_project": "--bad"}}},
        {"images": {"a": {"image": "x", "disk": 0}}},
        {"images": {"a": {"image": "x", "disk": True}}},
        {"images": {"bad name": {"image": "x"}}},
        {"folders": "bad"},
        {"folders": {"a": {"allow_project_images": "yes"}}},
        {"folders": {"a": {"hours": 99}}},
        {"folders": {"a": {"unknown": 1}}},
    ):
        with pytest.raises(ConfigError):
            Config.parse(good | bad)


async def test_custom_images(tmp_path, cloud, monkeypatch):
    """Named image presets and allow_project_images work end-to-end and show up in approval prompts."""
    (cloud.path / "images.json").write_text(
        json.dumps([{"name": "baked-cuda-1", "family": "baked-cuda", "description": "CUDA 12.4"}])
    )
    extra = {
        "allow_project_images": True,
        "images": {
            "cuda": {"image": "cuda-12-4-img", "disk": 120, "about": "CUDA preset"},
            "dl": {"image_family": "dl-fam", "image_project": "dl-proj"},
        },
    }
    async with running_hub(tmp_path, monkeypatch, **extra) as (daemon, hub), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        await phone.call("_yond/session/subscribe", sessionId=id)

        listed = await call_tool(hub, id, "list_machine_types")
        assert "cuda: cuda-12-4-img in a-project. CUDA preset" in listed
        assert "dl: family dl-fam in dl-proj" in listed
        assert "baked-cuda-1 (family: baked-cuda). CUDA 12.4" in listed

        # Invalid arguments rejected cleanly.
        for bad in (
            {"image": "cuda", "image_family": "baked-cuda"},
            {"image": "--inject"},
            {"image_family": "--inject"},
            {"image": ""},
        ):
            assert (await call_tool(hub, id, "start_machine", type="intel", reason="bench", **bad)).startswith("! ")

        # 1) Named exact-image preset with larger disk override.
        starting = asyncio.create_task(call_tool(hub, id, "start_machine", type="intel", hours=1, reason="render", image="cuda"))
        asked = await phone.update(id, "_yond/permission_requested")
        assert asked["toolCall"]["title"] == "Start a cloud machine for up to 1 hour: intel (big-1, image: cuda). render"
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
        assert "is ready" in await starting
        created = [json.loads(line) for line in cloud.log().splitlines() if '"create"' in line][-1]
        assert {"--image=cuda-12-4-img", "--image-project=a-project", "--boot-disk-size=120GB"} <= set(created)
        assert "as you asked" in await call_tool(hub, id, "delete_machine")

        # 2) Direct custom project image via allow_project_images.
        phone.notes.clear()
        starting = asyncio.create_task(call_tool(hub, id, "start_machine", type="intel", hours=1, reason="test", image="baked-cuda-1"))
        asked = await phone.update(id, "_yond/permission_requested")
        assert asked["toolCall"]["title"] == "Start a cloud machine for up to 1 hour: intel (big-1, image: baked-cuda-1). test"
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
        assert "is ready" in await starting
        created = [json.loads(line) for line in cloud.log().splitlines() if '"create"' in line][-1]
        assert {"--image=baked-cuda-1", "--image-project=a-project", "--boot-disk-size=50GB"} <= set(created)
        assert "as you asked" in await call_tool(hub, id, "delete_machine")

        # 3) Direct custom project image_family via allow_project_images.
        phone.notes.clear()
        starting = asyncio.create_task(call_tool(hub, id, "start_machine", type="intel", hours=1, reason="test", image_family="baked-cuda"))
        asked = await phone.update(id, "_yond/permission_requested")
        assert asked["toolCall"]["title"] == "Start a cloud machine for up to 1 hour: intel (big-1, image: family:baked-cuda). test"
        await phone.call("_yond/permission/answer", sessionId=id, requestId=asked["requestId"], optionId="yes")
        assert "is ready" in await starting
        created = [json.loads(line) for line in cloud.log().splitlines() if '"create"' in line][-1]
        assert {"--image-family=baked-cuda", "--image-project=a-project"} <= set(created)
        assert "as you asked" in await call_tool(hub, id, "delete_machine")

    # Without allow_project_images, unknown images and image_family are rejected.
    async with running_hub(tmp_path / "strict", monkeypatch, images={"cuda": {"image": "cuda-12-4-img"}}) as (daemon, hub), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        assert "Choose one of: cuda" in await call_tool(hub, id, "start_machine", type="intel", reason="x", image="other")
        assert "not enabled" in await call_tool(hub, id, "start_machine", type="intel", reason="x", image_family="baked-cuda")


async def test_folder_overrides(tmp_path, cloud, monkeypatch):
    """[machines.folders.<name>] overrides apply only to sessions in that folder (and its subfolders)."""
    root = tmp_path / "prj"
    gpu_dir = root / "gpu-proj" / "sub"
    other_dir = root / "other-proj"
    gpu_dir.mkdir(parents=True)
    other_dir.mkdir(parents=True)
    (cloud.path / "images.json").write_text(json.dumps([{"name": "baked-gpu-1", "family": "baked-gpu"}]))

    folders = {
        "gpu-proj": {
            "allow_project_images": True,
            "max_hours": 6,
            "types": {"gpu": {"machine": "g2-standard-4", "zone": "zone-b", "about": "L4"}},
            "images": {"optix": {"image": "optix-img", "disk": 80}},
        }
    }
    async with running_hub(tmp_path, monkeypatch, root=root, folders=folders) as (daemon, hub), daemon.phone() as phone:
        gpu_id = (await phone.call("session/new", cwd=str(gpu_dir)))["session"]["sessionId"]
        other_id = (await phone.call("session/new", cwd=str(other_dir)))["session"]["sessionId"]
        await phone.call("_yond/session/subscribe", sessionId=gpu_id)

        # other-proj does not see gpu type, optix preset, or project images.
        other_list = await call_tool(hub, other_id, "list_machine_types")
        assert "gpu:" not in other_list and "baked-gpu-1" not in other_list and "optix:" not in other_list
        assert "not enabled" in await call_tool(hub, other_id, "start_machine", type="intel", reason="x", image="baked-gpu-1")
        assert "No such" not in (err := await call_tool(hub, other_id, "start_machine", type="gpu", reason="x")) and err.startswith("! ")

        # gpu-proj/sub inherits gpu-proj overrides.
        gpu_list = await call_tool(hub, gpu_id, "list_machine_types")
        assert "gpu: g2-standard-4 in zone-b. L4" in gpu_list
        assert "optix: optix-img in a-project" in gpu_list
        assert "baked-gpu-1 (family: baked-gpu)" in gpu_list
        assert "6 hours at most" in gpu_list

        starting = asyncio.create_task(call_tool(hub, gpu_id, "start_machine", type="gpu", hours=5, reason="train", image="baked-gpu-1"))
        asked = await phone.update(gpu_id, "_yond/permission_requested")
        assert asked["toolCall"]["title"] == "Start a cloud machine for up to 5 hours: gpu (g2-standard-4, image: baked-gpu-1). train"
        await phone.call("_yond/permission/answer", sessionId=gpu_id, requestId=asked["requestId"], optionId="yes")
        assert "is ready" in await starting
        created = [json.loads(line) for line in cloud.log().splitlines() if '"create"' in line][-1]
        assert {"--machine-type=g2-standard-4", "--zone=zone-b", "--image=baked-gpu-1", "--max-run-duration=18000s"} <= set(created)
        assert "as you asked" in await call_tool(hub, gpu_id, "delete_machine")


def test_the_command_line(tmp_path, cloud):
    (tmp_path / "prj").mkdir()
    (tmp_path / "config/yondd").mkdir(parents=True)
    (tmp_path / "config/yondd/config.toml").write_text(f'root = "{tmp_path}/prj"\n{CONFIG}')
    (cloud.path / "yond-a.machine").touch()
    env = os.environ | {"HOME": str(tmp_path), "YOND_HOME": str(tmp_path / "data"), "XDG_CONFIG_HOME": str(tmp_path / "config"), "TZ": "XYZ-2"}
    run = lambda *args: subprocess.run([sys.executable, "-m", "yondd.cli", "machines", *args], env=env, capture_output=True, text=True).stdout  # noqa: E731
    assert "yond-a  big-1  zone-a  running, created 2027-01-01 06:30 XYZ\n" in run() and cloud.machines()
    assert "deleted" in run("--delete") and not cloud.machines() and "no machines" in run()
