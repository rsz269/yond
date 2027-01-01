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
from test_handover import Yondd
from test_web import http_request

from yondd.machines import Config, is_ours
from yondd.sandbox import ConfigError
from yondd.store import Store

GCLOUD = '''#!/usr/bin/python3
import json, os, sys, time
there = os.environ["FAKE_CLOUD"]
args = sys.argv[1:]
with open(there + "/log", "a") as log:
    log.write(json.dumps(args) + "\\n")
what, name = args[2], args[3]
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
    print(json.dumps([{"name": each[:-8], "zone": "https://x/zones/zone-a", "machineType": "x/big-1", "status": "RUNNING", "creationTimestamp": "now"}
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


pytestmark = pytest.mark.skipif(not shutil.which("bwrap"), reason="needs bubblewrap")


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
    assert is_ours({"_meta": {"claudeCode": {"toolName": "mcp__yond-machines__start_machine"}}})
    for other in ({}, {"name": "run", "rawInput": {"ServerName": "yond-machines"}}, {"name": "call_mcp_tool", "rawInput": None},
                  {"title": "mcp__yond-machines__x"}, {"_meta": {"claudeCode": {"toolName": "Bash"}}}):  # fmt: skip
        assert not is_ours(other)


def test_configuration():
    good = {"project": "p", "ssh_agent": "/s", "types": {"a": {"machine": "m", "zone": "z"}}}
    assert Config.parse(dict(good)).kinds["a"].disk == 50
    for bad in ({"project": "--x"}, {"ssh_agent": "s"}, {"hours": 9}, {"more": 1}, {"types": {}}, {"types": {"a": {"machine": "m --x", "zone": "z"}}}):
        with pytest.raises(ConfigError):
            Config.parse(good | bad)


def test_the_command_line(tmp_path, cloud):
    (tmp_path / "prj").mkdir()
    (tmp_path / "config/yondd").mkdir(parents=True)
    (tmp_path / "config/yondd/config.toml").write_text(f'root = "{tmp_path}/prj"\n{CONFIG}')
    (cloud.path / "yond-a.machine").touch()
    env = os.environ | {"HOME": str(tmp_path), "YOND_HOME": str(tmp_path / "data"), "XDG_CONFIG_HOME": str(tmp_path / "config")}
    run = lambda *args: subprocess.run([sys.executable, "-m", "yondd.cli", "machines", *args], env=env, capture_output=True, text=True).stdout  # noqa: E731
    assert "yond-a  big-1  zone-a  running" in run() and cloud.machines()
    assert "deleted" in run("--delete") and not cloud.machines() and "no machines" in run()
