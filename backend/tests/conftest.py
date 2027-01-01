import asyncio
import json
import sys
from contextlib import asynccontextmanager
from pathlib import Path

import pytest
from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed

from yondd import server
from yondd.agents import Profile
from yondd.hub import Hub
from yondd.store import Store

FAKE_AGENT = [sys.executable, str(Path(__file__).with_name("fake_agent.py"))]


class Phone:
    """A test client. Answers go to the caller; notifications pile up in `notes`."""

    def __init__(self, connection):
        self.connection, self.notes, self.pending, self.next_id = connection, [], {}, 0
        self.arrived = asyncio.Condition()
        self.reader = asyncio.create_task(self._read())

    async def _read(self):
        try:
            async for text in self.connection:
                message = json.loads(text)
                if "method" in message:
                    async with self.arrived:
                        self.notes.append(message)
                        self.arrived.notify_all()
                else:
                    self.pending.pop(message["id"]).set_result(message)
        except ConnectionClosed:
            pass  # tests look at the close code

    async def raw(self, method, timeout=10, **params):
        self.next_id += 1
        future = self.pending[self.next_id] = asyncio.get_running_loop().create_future()
        await self.connection.send(json.dumps({"jsonrpc": "2.0", "id": self.next_id, "method": method, "params": params}))
        return await asyncio.wait_for(future, timeout)

    async def call(self, method, **params):
        answer = await self.raw(method, **params)
        assert "error" not in answer, answer
        return answer["result"]

    async def error(self, method, **params):
        return (await self.raw(method, **params))["error"]

    def prompt(self, session, text, **params):
        return asyncio.create_task(self.raw("session/prompt", sessionId=session, prompt=[{"type": "text", "text": text}], **params))

    def updates(self, session):
        return [n["params"] for n in self.notes if n["method"] == "session/update" and n["params"]["sessionId"] == session]

    async def until(self, condition):
        """Waits until condition(self) is true, and returns what it returned."""
        async with asyncio.timeout(10), self.arrived:
            while not (value := condition(self)):
                await self.arrived.wait()
            return value

    async def update(self, session, kind):
        """Waits for the session's first update of this kind."""
        return await self.until(lambda p: next((u["update"] for u in p.updates(session) if u["update"]["sessionUpdate"] == kind), None))


class Daemon:
    def __init__(self, path: Path):
        self.path = path
        self.state = path / "agent.json"
        self.project = path / "project"
        self.project.mkdir(exist_ok=True)

    @asynccontextmanager
    async def running(self, command=FAKE_AGENT, others=(), terminals=lambda: set(), marks=lambda id: None, **options):
        first = Profile("agy", None, command, terminals=terminals, marks=marks, new={"mode": "accept-edits"})
        self.store = Store(self.path / "yondd.db")
        self.hub = Hub(self.store, [first, *others], **{"first_backoff": 0.01, "ready_timeout": 5} | options)
        listening = await server.start_server(self.hub, "127.0.0.1", 0, None)
        self.url = f"ws://127.0.0.1:{listening.sockets[0].getsockname()[1]}"
        running = asyncio.create_task(self.hub.run())
        try:
            yield self
        finally:
            running.cancel()
            await asyncio.gather(running, return_exceptions=True)
            listening.close()
            await listening.wait_closed()
            self.store.db.close()

    def token(self, name="phone"):
        return self.store.pair(self.store.create_pairing_code(), name)

    @asynccontextmanager
    async def phone(self, token=None):
        async with connect(self.url, additional_headers={"Authorization": f"Bearer {token or self.token()}"}) as connection:
            phone = Phone(connection)
            yield phone
            phone.reader.cancel()

    def starts(self):
        return json.loads(self.state.read_text())["starts"]


@pytest.fixture
def daemon(tmp_path, monkeypatch):
    monkeypatch.setenv("FAKE_AGENT_STATE", str(tmp_path / "agent.json"))
    monkeypatch.setattr(server, "REVOCATION_CHECK", 0.05)
    return Daemon(tmp_path)
