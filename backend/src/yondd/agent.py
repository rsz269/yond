"""Runs an agent, such as `agy acp`, restarts it when it dies or hangs, and speaks ACP with it."""

import asyncio
import json
import logging
import os
import signal
import time
from collections.abc import Awaitable, Callable

from . import rpc
from .rpc import RpcError

log = logging.getLogger("yondd.agent")

INITIALIZE = {
    "protocolVersion": 1,
    # The agent works on this machine, so it can read files and run commands by itself.
    "clientCapabilities": {"fs": {"readTextFile": False, "writeTextFile": False}, "terminal": False},
    "clientInfo": {"name": "yondd", "version": "0.1.0"},
}
MAX_LINE = 256 * 1024 * 1024  # one JSON message; tool output can be big


class AgentUnavailable(RpcError):
    def __init__(self, message: str):
        super().__init__(rpc.AGENT_UNAVAILABLE, message)


class Agent:
    """
    `on_update` gets every session/update, in order. `on_request` answers the agent's own requests.
    `on_state` is told whenever `ready` changes, and `on_notice` of whatever else the agent says by itself.

    With `idle_after`, it runs only while it is used: from the first request on, until nothing has happened for so long.
    """

    def __init__(
        self,
        command: list[str] | Callable[[], list[str]],
        *,
        on_update: Callable[[str, dict], None],
        on_request: Callable[[str, dict], Awaitable[dict]],
        on_state: Callable[[], None] = lambda: None,
        on_notice: Callable[[str, dict], None] = lambda method, params: None,
        first_backoff: float = 1,
        max_backoff: float = 60,
        ping_interval: float = 60,
        ping_timeout: float = 30,
        ready_timeout: float = 30,
        before_exec: Callable[[], None] | None = None,
        idle_after: float | None = None,
    ):
        self.command, self.before_exec = command, before_exec
        self.on_update, self.on_request, self.on_state, self.on_notice = on_update, on_request, on_state, on_notice
        self.first_backoff, self.max_backoff = first_backoff, max_backoff
        self.ping_interval, self.ping_timeout, self.ready_timeout = ping_interval, ping_timeout, ready_timeout
        self.info: dict = {}  # the agent's answer to `initialize`
        self.generation = 0  # counts starts; sessions loaded in an earlier one are gone
        self._ready = asyncio.Event()
        self._process: asyncio.subprocess.Process | None = None
        self._pending: dict[int, asyncio.Future] = {}
        self._next_id = 0
        self._tasks: set[asyncio.Task] = set()
        self._restarting = False
        self.idle_after = idle_after
        self._wanted = asyncio.Event()
        self._users = 0  # requests that are not our own
        self._last_used = 0.0
        if idle_after is None:
            self._wanted.set()

    @property
    def ready(self) -> bool:
        return self._ready.is_set()

    async def run(self) -> None:
        """Keeps the agent alive until cancelled."""
        backoff = self.first_backoff
        while True:
            await self._wanted.wait()
            started = time.monotonic()
            try:
                await self._run_once()
            except (OSError, RpcError, TimeoutError, ValueError) as exc:
                log.error("agent failed: %s", exc or type(exc).__name__)
            if self._restarting:
                self._restarting = False
                continue
            if not self._wanted.is_set():
                continue
            if time.monotonic() - started > self.max_backoff:
                backoff = self.first_backoff
            log.warning("restarting the agent in %gs", backoff)
            await asyncio.sleep(backoff)
            if self.idle_after is not None and not self._users:
                self._wanted.clear()
            backoff = min(backoff * 2, self.max_backoff)

    async def restart(self) -> None:
        """For an agent that has forgotten everything. It is ready when this returns."""
        before = self.generation
        if self.ready and self._process and self._process.stdin:
            self._restarting = True
            self._ready.clear()  # requests from now on wait for the next one
            self._process.stdin.close()
        try:
            async with asyncio.timeout(self.ready_timeout):
                while self.generation == before:
                    await self._ready.wait()
        except TimeoutError:
            raise AgentUnavailable("The agent is not running.") from None

    async def request(self, method: str, params: dict, timeout: float | None = None) -> dict:
        """Waits for the agent to be up, then asks it. No timeout by default: a turn may take hours."""
        self._users += 1
        self._wanted.set()
        try:
            try:
                await asyncio.wait_for(self._ready.wait(), self.ready_timeout)
            except TimeoutError:
                raise AgentUnavailable("The agent is not running.") from None
            return await self._request(method, params, timeout)
        finally:
            self._users -= 1
            self._last_used = time.monotonic()

    async def notify(self, method: str, params: dict) -> None:
        if self.ready:
            await self._send(rpc.notification(method, params))

    async def _run_once(self) -> None:
        command = self.command() if callable(self.command) else self.command
        self._process = process = await asyncio.create_subprocess_exec(
            *command,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            limit=MAX_LINE,
            preexec_fn=self.before_exec,
            start_new_session=True,  # so that its children can be stopped with it
        )
        log.info("agent started, pid %d", process.pid)
        reader = asyncio.create_task(self._read(process))
        others = [asyncio.create_task(self._log_stderr(process)), asyncio.create_task(self._supervise())]
        try:
            # Ends when the agent closes its output (it exited) or the supervisor gives up on it.
            await asyncio.wait([reader, others[1]], return_when=asyncio.FIRST_COMPLETED)
            for task in (reader, others[1]):
                if task.done():
                    task.result()
        finally:
            was_ready = self.ready
            self._ready.clear()
            for task in (reader, *others, *self._tasks):
                task.cancel()
            pending, self._pending = self._pending, {}
            for future in pending.values():
                if not future.done():
                    future.set_exception(AgentUnavailable("The agent stopped."))
            if was_ready:
                self.on_state()
            await self._stop(process)
            log.info("agent exited with code %s", process.returncode)

    async def _supervise(self) -> None:
        self.info = await self._request("initialize", INITIALIZE, self.ready_timeout)
        self.generation += 1
        self._ready.set()
        self.on_state()
        missed = 0
        self._last_used = time.monotonic()
        while missed < 2:
            await asyncio.sleep(self.ping_interval)
            if self.idle_after is not None and not self._users and time.monotonic() - self._last_used > self.idle_after:
                log.info("stopping the agent, since nobody uses it")
                self._wanted.clear()
                self._ready.clear()
                return
            try:
                # The cheapest question there is: which sessions exist in a folder that does not.
                await self._request("session/list", {"cwd": "/nonexistent"}, self.ping_timeout)
                missed = 0
            except TimeoutError:
                missed += 1
                log.warning("agent did not answer within %gs", self.ping_timeout)
            except AgentUnavailable:
                return
            except RpcError:
                missed = 0  # an error is an answer
        raise AgentUnavailable("the agent hangs")

    async def _stop(self, process: asyncio.subprocess.Process) -> None:
        if process.stdin:
            process.stdin.close()  # agy takes this as the request to exit
        try:
            await asyncio.wait_for(process.wait(), 3)
        except TimeoutError:
            log.warning("agent did not exit; killing it")
        try:
            os.killpg(process.pid, signal.SIGKILL)  # whatever is left of its process group
        except ProcessLookupError:
            pass
        await process.wait()

    async def _request(self, method: str, params: dict, timeout: float | None = None) -> dict:
        self._next_id += 1
        id = self._next_id
        future = self._pending[id] = asyncio.get_running_loop().create_future()
        try:
            await self._send(rpc.request(id, method, params))
            return await asyncio.wait_for(future, timeout)
        finally:
            self._pending.pop(id, None)

    async def _send(self, message: dict) -> None:
        assert self._process and self._process.stdin
        try:
            self._process.stdin.write(rpc.dumps(message).encode() + b"\n")
            await self._process.stdin.drain()
        except ConnectionError:
            raise AgentUnavailable("The agent stopped.") from None

    async def _read(self, process: asyncio.subprocess.Process) -> None:
        assert process.stdout
        while line := await process.stdout.readline():
            try:
                message = json.loads(line)
            except ValueError:
                log.warning("agent wrote something that is not JSON: %.200r", line)
                continue
            if "method" not in message:
                future = self._pending.get(message.get("id"))
                if future and not future.done():
                    if "error" in message:
                        future.set_exception(RpcError.from_json(message["error"]))
                    else:
                        future.set_result(message.get("result") or {})
            elif "id" in message:
                task = asyncio.create_task(self._answer(message))
                self._tasks.add(task)
                task.add_done_callback(self._tasks.discard)
            elif message["method"] == "session/update":
                params = message["params"]
                self._last_used = time.monotonic()
                try:
                    self.on_update(params["sessionId"], params["update"])
                except Exception:
                    log.exception("could not handle an update")
            else:
                self.on_notice(message["method"], message.get("params") or {})

    async def _answer(self, message: dict) -> None:
        try:
            answer = rpc.result(message["id"], await self.on_request(message["method"], message.get("params") or {}))
        except RpcError as exc:
            answer = rpc.error(message["id"], exc)
        await self._send(answer)

    async def _log_stderr(self, process: asyncio.subprocess.Process) -> None:
        assert process.stderr
        while chunk := await process.stderr.read(4096):
            log.debug("agent stderr: %s", chunk.decode(errors="replace").rstrip())
