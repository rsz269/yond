"""Runs an agent, such as `agy acp`, restarts it when it dies or hangs, and speaks ACP with it."""

import asyncio
import base64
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
    "clientCapabilities": {"fs": {"readTextFile": False, "writeTextFile": False}, "terminal": False, "session": {"compaction": {}}},
    "clientInfo": {"name": "yondd", "version": "0.1.0"},
}
PING = ("session/list", {"cwd": "/nonexistent"})  # the cheapest question there is: which sessions are in a folder that is not
MAX_LINE = 256 * 1024 * 1024  # one JSON message; tool output can be big


class AgentUnavailable(RpcError):
    def __init__(self, message: str):
        super().__init__(rpc.AGENT_UNAVAILABLE, message)


class _Adopted:
    """A process that the yondd before us has started, in place of asyncio's."""

    def __init__(self, pid: int):
        self.pid = pid
        self.returncode: int | None = None
        self._exited = asyncio.Event()

    @classmethod
    async def take(cls, pid: int, pipes: list[int], unread: bytes) -> _Adopted:
        self, loop = cls(pid), asyncio.get_running_loop()
        transport, protocol = await loop.connect_write_pipe(asyncio.streams.FlowControlMixin, open(pipes[0], "wb", 0))
        self.stdin = asyncio.StreamWriter(transport, protocol, None, loop)
        self.stdout, self.stderr = asyncio.StreamReader(MAX_LINE), asyncio.StreamReader()
        self.stdout.feed_data(unread)
        for reader, pipe in ((self.stdout, pipes[1]), (self.stderr, pipes[2])):
            await loop.connect_read_pipe(lambda reader=reader: asyncio.StreamReaderProtocol(reader), open(pipe, "rb", 0))
        handle = os.pidfd_open(pid)

        def exited() -> None:
            loop.remove_reader(handle)
            os.close(handle)
            self.returncode = os.waitstatus_to_exitcode(os.waitpid(pid, 0)[1])
            self._exited.set()

        loop.add_reader(handle, exited)
        return self

    async def wait(self) -> int | None:
        await self._exited.wait()
        return self.returncode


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
        self._process: asyncio.subprocess.Process | _Adopted | None = None
        self._pipes: list[int] = []
        self._command: list[str] = []  # that it was started with
        self._adopted: dict | None = None  # what we know of one that runs already
        self._outdated = False  # whether it was started in another way than it would be now
        self._pending: dict[int, asyncio.Future] = {}
        self._sent: dict[int, tuple[str, dict]] = {}  # what these ask for
        self._tags: dict[int, str] = {}  # optional local tag per request, kept across handover
        self._asked: dict[int, dict] = {}  # its own requests that we have not answered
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

    async def request(self, method: str, params: dict, timeout: float | None = None, *, tag: str | None = None) -> dict:
        """Waits for the agent to be up, then asks it. No timeout by default: a turn may take hours."""
        self._users += 1
        self._wanted.set()
        try:
            try:
                await asyncio.wait_for(self._ready.wait(), self.ready_timeout)
            except TimeoutError:
                raise AgentUnavailable("The agent is not running.") from None
            return await self._request(method, params, timeout, tag=tag)
        finally:
            self._users -= 1
            self._last_used = time.monotonic()

    def busy_with(self) -> list[tuple[str, dict]] | None:
        """What it has been asked and not answered yet. None if it is not in a state to be handed over right now."""
        if not self._process or self._process.returncode is not None:
            return [] if not self._users else None
        assert self._process.stdin
        settled = self.ready and not self._restarting and not self._process.stdin.transport.get_write_buffer_size()
        if not settled or any(future.done() for future in self._pending.values()):
            return None
        pings = [sent for sent in self._sent.values() if sent == PING]
        return [sent for sent in self._sent.values() if sent != PING] if self._users == len(self._sent) - len(pings) else None

    def hand_over(self) -> dict | None:
        """All that another yondd needs to go on with it. Only if `busy_with` has just said that this is possible."""
        if not self._process or self._process.returncode is not None:
            return None
        assert self._process.stdout
        return {
            "pid": self._process.pid,
            "pipes": self._pipes,
            "unread": base64.b64encode(bytes(self._process.stdout._buffer)).decode(),  # the rest is still in the pipe
            "command": self._command,
            "info": self.info,
            "generation": self.generation,
            "next_id": self._next_id,
            "sent": [
                [id, method, {"sessionId": params.get("sessionId"), **({"messageId": tag} if (tag := self._tags.get(id)) else {})}]
                for id, (method, params) in self._sent.items()
                if (method, params) != PING
            ],
            "asked": list(self._asked.values()),
        }

    def adopt(self, state: dict) -> list[tuple[str, dict, Awaitable[dict]]]:
        """To go on with one that was handed over, once `run` is called. Returns what it was asked, with the answers."""
        self._adopted = state
        self.info, self.generation, self._next_id = state["info"], state["generation"], state["next_id"]
        self._wanted.set()
        answers = []
        for id, method, params in state["sent"]:
            self._pending[id] = asyncio.get_running_loop().create_future()
            self._sent[id] = (method, params)
            if message_id := params.get("messageId"):
                self._tags[id] = message_id
            self._users += 1
            answers.append((method, params, self._answer_to(id)))
        return answers

    async def _answer_to(self, id: int) -> dict:
        try:
            return await self._pending[id]
        finally:
            self._pending.pop(id, None)
            self._sent.pop(id, None)
            self._tags.pop(id, None)
            self._users -= 1
            self._last_used = time.monotonic()

    async def _start(self) -> asyncio.subprocess.Process | _Adopted:
        command = self.command() if callable(self.command) else self.command
        if state := self._adopted:
            self._adopted = None
            self._command, self._pipes = state["command"], state["pipes"]
            self._outdated = command != self._command
            log.info("going on with the running agent, pid %d", state["pid"])
            return await _Adopted.take(state["pid"], self._pipes, base64.b64decode(state["unread"]))
        process = await asyncio.create_subprocess_exec(
            *command,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            limit=MAX_LINE,
            preexec_fn=self.before_exec,
            start_new_session=True,  # so that its children can be stopped with it
        )
        self._command, self._outdated = command, False
        self._pipes = [process._transport.get_pipe_transport(i).get_extra_info("pipe").fileno() for i in range(3)]
        log.info("agent started, pid %d", process.pid)
        return process

    async def notify(self, method: str, params: dict) -> None:
        if self.ready:
            await self._send(rpc.notification(method, params))

    async def _run_once(self) -> None:
        adopted = self._adopted
        self._process = process = await self._start()
        for message in adopted["asked"] if adopted else []:
            self._take_request(message)
        reader = asyncio.create_task(self._read(process))
        others = [asyncio.create_task(self._log_stderr(process)), asyncio.create_task(self._supervise(known=adopted is not None))]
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

    async def _supervise(self, known: bool) -> None:
        if not known:
            self.info = await self._request("initialize", INITIALIZE, self.ready_timeout)
            self.generation += 1
        self._ready.set()
        self.on_state()
        missed = 0
        self._last_used = time.monotonic()
        while missed < 2:
            await self._pause()
            if self._outdated and not self._users:
                log.info("restarting the agent, since it is to run in another way")
                self._restarting = True
                self._ready.clear()
                return
            if self.idle_after is not None and not self._users and time.monotonic() - self._last_used > self.idle_after:
                log.info("stopping the agent, since nobody uses it")
                self._wanted.clear()
                self._ready.clear()
                return
            try:
                await self._request(*PING, self.ping_timeout)
                missed = 0
            except TimeoutError:
                missed += 1
                log.warning("agent did not answer within %gs", self.ping_timeout)
            except AgentUnavailable:
                return
            except RpcError:
                missed = 0  # an error is an answer
        raise AgentUnavailable("the agent hangs")

    async def _pause(self) -> None:
        """Until the next ping, or until an outdated one can be restarted."""
        until = time.monotonic() + self.ping_interval
        while (left := until - time.monotonic()) > 0 and not (self._outdated and not self._users):
            await asyncio.sleep(min(left, 1) if self._outdated else left)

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

    async def _request(self, method: str, params: dict, timeout: float | None = None, *, tag: str | None = None) -> dict:
        self._next_id += 1
        id = self._next_id
        future = self._pending[id] = asyncio.get_running_loop().create_future()
        self._sent[id] = (method, params)
        if tag is not None:
            self._tags[id] = tag
        try:
            await self._send(rpc.request(id, method, params))
            return await asyncio.wait_for(future, timeout)
        finally:
            self._pending.pop(id, None)
            self._sent.pop(id, None)
            self._tags.pop(id, None)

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
                self._take_request(message)
            elif message["method"] == "session/update":
                params = message["params"]
                self._last_used = time.monotonic()
                try:
                    self.on_update(params["sessionId"], params["update"])
                except Exception:
                    log.exception("could not handle an update")
            else:
                self.on_notice(message["method"], message.get("params") or {})

    def _take_request(self, message: dict) -> None:
        self._asked[message["id"]] = message
        task = asyncio.create_task(self._answer(message))
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)
        task.add_done_callback(lambda _: self._asked.pop(message["id"], None))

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
