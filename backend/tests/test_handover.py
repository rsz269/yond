"""The daemon replaces itself while agents work, which must not notice."""

import asyncio
import json
import os
import shutil
import signal
import socket
import sqlite3
import subprocess
import sys
from contextlib import asynccontextmanager, closing
from pathlib import Path

import pytest
from conftest import Phone
from websockets.asyncio.client import unix_connect

BACKEND = Path(__file__).parents[1]


class Yondd:
    """The real program."""

    def __init__(self, path, sandbox, more=""):
        self.path, self.state = path, path / "prj/agent.json"
        (path / "prj").mkdir()
        (path / "config/yondd").mkdir(parents=True)
        self.config = path / "config/yondd/config.toml"
        if sandbox:
            self.config.write_text(f'root = "{path}/prj"\nread_only = ["{BACKEND}/tests"]\n{more}')
        self.env = os.environ | {
            "HOME": str(path), "YOND_HOME": str(path / "data"), "XDG_CONFIG_HOME": str(path / "config"), "PYTHONPATH": str(BACKEND / "src"),
        }  # fmt: skip
        agent = f"env FAKE_AGENT_STATE={self.state} /usr/bin/python3 {BACKEND}/tests/fake_agent.py"
        how = [] if sandbox else ["--no-sandbox"]
        self.log = path / "log"
        with open(self.log, "w") as log:
            command = [sys.executable, "-m", "yondd.cli", "run", "--host", "127.0.0.1", "--port", "0", *how, "--agent", agent]
            self.process = subprocess.Popen(command, env=self.env, stderr=log)

    async def says(self, text, times=1):
        async with asyncio.timeout(15):
            while self.log.read_text().count(text) < times:
                assert self.process.poll() is None, self.log.read_text()
                await asyncio.sleep(0.01)

    @asynccontextmanager
    async def phone(self):
        async with unix_connect(str(self.path / "data/yondd.sock"), "ws://localhost/") as connection:
            phone = Phone(connection)
            yield phone
            phone.reader.cancel()

    async def reload(self, times=1):
        self.process.send_signal(signal.SIGHUP)
        await self.says("going on with the running agent", times)
        await self.says("listening on", times + 1)

    def starts(self):
        return json.loads(self.state.read_text())["starts"]


@pytest.fixture(params=[False, True], ids=["bare", "sandboxed"])
def yondd(tmp_path, request):
    if request.param and not shutil.which("bwrap"):
        pytest.skip("needs bubblewrap")
    yondd = Yondd(tmp_path, request.param)
    yield yondd
    yondd.process.terminate()
    yondd.process.wait(10)


def kinds(phone, session):
    return [each["update"]["sessionUpdate"] for each in phone.updates(session)]


def ended(phone, session):
    return [each["update"]["stopReason"] for each in phone.updates(session) if each["update"]["sessionUpdate"] == "_yond/turn_ended"]


async def test_the_web_port_stays_taken(yondd):
    """Or an agent could take it while we are replaced, and get what the browser sends."""
    await yondd.says("listening on")
    port = int(yondd.log.read_text().split("web client on port ")[1].split(";")[0])
    link = subprocess.run([sys.executable, "-m", "yondd.cli", "web"], env=yondd.env, capture_output=True, text=True).stdout
    assert f"http://127.0.0.1:{port}/#code=" in link

    taken, done = [], asyncio.Event()

    async def grab():
        while not done.is_set():
            with socket.socket() as thief:
                try:
                    thief.bind(("127.0.0.1", port))
                    thief.listen()
                    taken.append(1)
                except OSError:
                    pass
            await asyncio.sleep(0)

    thief = asyncio.create_task(grab())
    async with yondd.phone() as phone:
        await phone.call("session/list")
    await yondd.reload()
    done.set()
    await thief
    assert not taken and yondd.log.read_text().count(f"web client on port {port};") == 2
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    writer.write(f"GET /api/info HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n\r\n".encode())
    assert b" 401 " in await asyncio.wait_for(reader.readline(), 5)
    writer.close()


async def test_agents_go_on(yondd):
    await yondd.says("listening on")
    async with yondd.phone() as phone:
        waits, asks = [(await phone.call("session/new", cwd=str(yondd.path / "prj")))["session"]["sessionId"] for _ in range(2)]
        for session, text in ((waits, "wait"), (asks, "ask")):
            await phone.call("_yond/session/subscribe", sessionId=session)
            phone.prompt(session, text, messageId=text)
        await phone.update(waits, "agent_message_chunk")
        request = await phone.update(asks, "_yond/permission_requested")
    for times in (1, 2):  # the second time from one that has taken over itself
        await yondd.reload(times)
    async with yondd.phone() as phone:
        about = {each["sessionId"]: each["_meta"] for each in (await phone.call("session/list"))["sessions"]}
        assert about[waits]["running"] and about[asks]["pendingPermissions"] == 1
        for session in (waits, asks):
            await phone.call("_yond/session/subscribe", sessionId=session)
        await phone.call("_yond/permission/answer", sessionId=asks, requestId=request["requestId"], optionId="yes")
        await phone.until(lambda p: ended(p, asks) == ["end_turn"])
        assert kinds(phone, asks).count("_yond/permission_requested") == 1
        assert not ended(phone, waits)
        await phone.prompt(waits, "wait", messageId="wait")  # as clients do after a lost connection
        await phone.call("session/cancel", sessionId=waits)
        await phone.until(lambda p: ended(p, waits) == ["cancelled"])
        await phone.prompt(asks, "more")
        assert ended(phone, asks) == ["end_turn", "end_turn"] and yondd.starts() == 1
    await yondd.reload(3)  # also with nothing to do
    assert yondd.process.poll() is None


async def test_a_lost_question_comes_back(yondd):
    """One that waits, but that the history no longer has."""
    await yondd.says("listening on")
    async with yondd.phone() as phone:
        session = (await phone.call("session/new", cwd=str(yondd.path / "prj")))["session"]["sessionId"]
        await phone.call("_yond/session/subscribe", sessionId=session)
        phone.prompt(session, "ask", messageId="ask")
        lost = await phone.update(session, "_yond/permission_requested")
    with closing(sqlite3.connect(yondd.path / "data/yondd.db", autocommit=True)) as db:
        assert db.execute("DELETE FROM events WHERE data LIKE '%permission_requested%'").rowcount == 1
    await yondd.reload()
    async with yondd.phone() as phone:
        await phone.call("_yond/session/subscribe", sessionId=session)
        assert await phone.update(session, "_yond/permission_requested") == lost
        await phone.call("_yond/permission/answer", sessionId=session, requestId=lost["requestId"], optionId="yes")
        await phone.until(lambda p: ended(p, session) == ["end_turn"])


async def test_what_comes_meanwhile(yondd):
    """Much output, while the daemon is replaced again and again."""
    await yondd.says("listening on")
    async with yondd.phone() as phone:
        session = (await phone.call("session/new", cwd=str(yondd.path / "prj")))["session"]["sessionId"]
        phone.prompt(session, "count", messageId="count")
        await asyncio.sleep(0.3)
    for times in (1, 2, 3):
        await yondd.reload(times)
    async with yondd.phone() as phone:
        await phone.call("_yond/session/subscribe", sessionId=session)
        await phone.until(lambda p: ended(p, session) == ["end_turn"])
        said = [each["update"]["content"]["text"] for each in phone.updates(session) if each["update"]["sessionUpdate"] == "agent_message_chunk"]
        assert [text.strip() for text in said] == [str(i) for i in range(len(said))] and len(said) == 3000
    assert yondd.starts() == 1


async def test_a_broken_configuration(yondd):
    await yondd.says("listening on")
    yondd.config.write_text("root = 1")
    yondd.process.send_signal(signal.SIGHUP)
    await yondd.says("staying with the running yondd")
    async with yondd.phone() as phone:
        await phone.call("initialize")


async def test_a_new_configuration(yondd):
    """It applies to an agent that runs already once that has nothing to do."""
    if not yondd.config.exists():
        pytest.skip("only with a sandbox")
    await yondd.says("listening on")
    async with yondd.phone() as phone:
        session = (await phone.call("session/new", cwd=str(yondd.path / "prj")))["session"]["sessionId"]
        phone.prompt(session, "wait", messageId="wait")
        await asyncio.sleep(0.3)
    (yondd.path / "tools").mkdir()
    yondd.config.write_text(yondd.config.read_text().replace('read_only = [', f'read_only = ["{yondd.path}/tools", '))
    await yondd.reload()
    async with yondd.phone() as phone:
        await phone.call("_yond/session/subscribe", sessionId=session)
        await asyncio.sleep(1.5)
        assert yondd.starts() == 1
        await phone.call("session/cancel", sessionId=session)
        await yondd.says("it is to run in another way")
        await phone.prompt(session, "more")
        assert ended(phone, session) == ["cancelled", "end_turn"] and yondd.starts() == 2


async def test_the_agent_dies_later(yondd):
    """It is noticed, although this yondd did not start it."""
    await yondd.says("listening on")
    async with yondd.phone() as phone:
        session = (await phone.call("session/new", cwd=str(yondd.path / "prj")))["session"]["sessionId"]
    await yondd.reload()
    async with yondd.phone() as phone:
        await phone.call("_yond/session/subscribe", sessionId=session)
        await phone.prompt(session, "crash")
        assert ended(phone, session) == ["interrupted"]
        await phone.prompt(session, "again")
        assert ended(phone, session) == ["interrupted", "end_turn"] and yondd.starts() == 2
