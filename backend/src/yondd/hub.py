"""
The sessions: what happens in them is written to the store as numbered events, which clients read.

An event is an ACP session/update, or one of our own:
    _yond/turn_ended            stopReason, messageId?, or error
    _yond/permission_requested  requestId, toolCall, options
    _yond/permission_resolved   requestId, outcome
    _yond/history_replaced      what came before no longer counts: the conversation has gone on elsewhere
"""

import asyncio
import base64
import json
import logging
import os
import secrets
import signal
import time
import uuid
from collections import defaultdict, deque
from collections.abc import Awaitable, Callable, Coroutine
from dataclasses import replace
from pathlib import Path

from . import claude, machines, pictures, rpc, usage
from .agent import Agent, AgentUnavailable
from .agents import Profile
from .diffs import compact
from .rpc import RpcError
from .sandbox import Sandbox, scope_sockets
from .store import Store, now

log = logging.getLogger("yondd.hub")

CONFIG_KEYS = ("models", "modes", "configOptions")
USAGE_AGE = 30.0  # seconds for which an answer about the quota will do
TERMINALS_CHECK = 2.0  # seconds; only while a client is connected
ACCEPT_ALL = "_yond/accept_all"  # a setting of our own: we answer the agent's permission requests ourselves
COALESCE = "_yond/coalesce"  # per-session UI setting: group consecutive tool calls into a summary row
ORDER = ("model", "thought_level", "effort", "mode")  # which levels there are depends on the model
SIGNED_OUT = -32000  # ACP's "authentication required"
IDLE = 300.0  # seconds after which an agent that runs on demand stops
LIST_WAIT = 3.0  # seconds; a list does not wait longer for one agent
MAX_IMPORTED = 64 * 1024 * 1024  # bytes of pictures to keep of a session's history, the latest first


def without_repeats(updates: list[dict]) -> list[dict]:
    """Claude's record of a long conversation can have a part of it twice, for a while, when it has been summarized."""
    seen, kept = {}, []
    for update in updates:
        if id := update.get("toolCallId") or update.get("messageId"):
            same = seen.setdefault((update.get("sessionUpdate"), id), [])
            if update in same:
                continue
            same.append(update)
        kept.append(update)
    return kept


def what_follows(known: list[dict], end: list[dict]) -> list[dict] | None:
    """What `end` has after the last of `known`, if all of `known` from where `end` begins is the same there."""
    for start in range(max(0, len(known) - len(end)), len(known)):
        if known[start] == end[0] and known[start:] == end[: len(known) - start]:
            return end[len(known) - start :]
    return None


class _Compactions:
    """Turns ACP compaction updates into collapsible tool calls that every client already understands."""

    def __init__(self):
        self._state: dict[str, dict] = {}

    def apply(self, update: dict) -> dict | None:
        kind = update.get("sessionUpdate")
        cid = update.get("compactionId")
        if not isinstance(cid, str) or not cid:
            return None
        state = self._state.setdefault(cid, {"opened": False, "done": False, "chunks": []})
        if kind == "compaction_summary_chunk":
            text = (update.get("content") or {}).get("text")
            if isinstance(text, str):
                state["chunks"].append(text)
            return None
        status = update.get("status")
        parts = [block["text"] for block in (update.get("summary") or []) if isinstance(block, dict) and isinstance(block.get("text"), str)]
        summary = "\n".join(parts).strip() or "".join(state["chunks"]).strip()
        error = update.get("error") if isinstance(update.get("error"), str) else ""
        if status == "in_progress":
            if state["opened"] or state["done"]:
                return None
            state["opened"] = True
            return {"sessionUpdate": "tool_call", "toolCallId": cid, "title": "Compacting conversation", "kind": "think", "status": "in_progress"}
        if status not in ("completed", "failed", "cancelled"):
            return None
        if state["done"] and not summary and not error:
            return None
        event = "tool_call_update" if state["opened"] else "tool_call"
        state["opened"] = state["done"] = True
        state["chunks"].clear()
        titles = {"completed": "Compacted conversation", "failed": "Compaction failed", "cancelled": "Compaction cancelled"}
        call: dict = {
            "sessionUpdate": event,
            "toolCallId": cid,
            "title": titles[status],
            "kind": "think",
            "status": "completed" if status == "completed" else "failed",
        }
        if output := (error or summary) if status == "failed" else summary:
            call["content"] = [{"type": "content", "content": {"type": "text", "text": output}}]
        return call


class _Import:
    """What has come of a session's history so far."""

    def __init__(self):
        self.updates: list[dict] = []
        self.blobs: deque[tuple[str, bytes]] = deque()
        self.size = 0
        self.compactions = _Compactions()

    def keep(self, id: str, data: bytes) -> None:
        self.blobs.append((id, data))
        self.size += len(data)
        while self.size > MAX_IMPORTED and len(self.blobs) > 1:
            self.size -= len(self.blobs.popleft()[1])


class Hub:
    def __init__(
        self,
        store: Store,
        profiles: list[Profile],
        *,
        sandbox: Sandbox | None = None,
        idle_after: float = IDLE,
        before: dict | None = None,
        **agent_options,
    ):
        """
        The first of the agents is the one that clients get if they do not say which. `before` is what `hand_over` of
        the hub before us has returned, if it was in this process.
        """
        self.store = store
        self.sandbox = sandbox
        self.profiles = {profile.id: profile for profile in profiles}
        if sandbox:
            agent_options["before_exec"] = scope_sockets

        def make(profile: Profile, **more) -> Agent:
            command = (lambda: sandbox.command(profile.command, profile.home())) if sandbox else profile.command
            return Agent(command, on_update=self._on_update, on_request=self._on_request, **agent_options, **more)

        self._new_agent = make
        # The agents' conversations with our MCP server, by the token that each of them uses, once we know its id.
        self.tokens: dict[str, str | None] = before.get("tokens", {}) if before else {}
        self.mcp_url: str | None = None  # where that is; without, they get none
        self.machines: machines.Machines | None = None
        if sandbox and sandbox.machines:
            config = machines.Config.parse(dict(sandbox.machines), root=sandbox.root)
            self.machines = machines.Machines(
                config, store, sandbox.data, self._ask_about_machine, self._wake_for_machine, goes_on=before is not None
            )
        self.agents = {
            profile.id: make(
                profile,
                on_state=self._on_agent_state,
                on_notice=self._on_notice,
                idle_after=idle_after if profile.on_demand else None,
            )
            for profile in profiles
        }
        self.agent = self.agents[profiles[0].id]
        self.listeners: set[Callable[[str | None], None]] = set()  # called with a session id, or None for the agent
        self._loaded: dict[str, tuple[int, str | None]] = {}  # session id -> the agent generation that has it, and as of which mark
        self._importing: dict[str, _Import] = {}  # by session id
        self._compactions: defaultdict[str, _Compactions] = defaultdict(_Compactions)  # live compactions, by session id
        self._versions: dict[str, object] = {}  # of the agents' lists of sessions, as we last got them
        self._syncing: dict[str, asyncio.Task] = {}  # by agent
        self._locks: defaultdict[str, asyncio.Lock] = defaultdict(asyncio.Lock)
        self._new_events: defaultdict[str, asyncio.Event] = defaultdict(asyncio.Event)
        self._permissions: dict[str, tuple[str, list[dict], asyncio.Future]] = {}
        self._questions: dict[asyncio.Future, dict] = {}  # these, as the agents have put them
        self._prompting = 0  # how many prompts are under way
        self._pending_messages: defaultdict[str, list[str]] = defaultdict(list)  # messageIds of open turns, by session
        self._waking: set[str] = set()  # sessions about to be prompted for their cloud machine
        self._tasks: set[asyncio.Task] = set()
        self._terminals: set[str] = set()  # the sessions open in one
        self._shells: dict[str, int] = {}  # live background shells per session
        self._loaded_at: dict[str, int] = {}  # epoch ms when we loaded a session
        # The quota is asked for in a session of its own, which nobody gets to see.
        self._usage_session: str | None = store.get_meta("usage_session")
        self._usage_generation = -1  # of the agent that has it open
        self._usage_said: list[str] = []
        self._usage: dict[str, list[dict]] = {}
        self._usage_until = 0.0
        self._usage_lock = asyncio.Lock()
        self._claude_limits: list[dict] = json.loads(store.get_meta("claude_limits") or "[]")
        self._decoders = asyncio.Semaphore(2)  # large pictures take much memory
        self._compact_stored()
        self._migrate_compactions()
        self._migrate_machine_notes()
        going_on = self._take_over(before) if before else []
        # Turns that were running when the daemon last stopped.
        for session in store.sessions():
            if session["open_turns"] and session["id"] in going_on:
                store.update_session(session["id"], open_turns=going_on.count(session["id"]))
            elif session["open_turns"]:
                store.append(session["id"], {"sessionUpdate": "_yond/turn_ended", "stopReason": "interrupted"})
                store.update_session(session["id"], open_turns=0)
                self._keep_mark(session["id"])

    def hand_over(self) -> dict | None:
        """
        What the hub after us needs so that the agents and their turns just go on. None if that is not possible right
        now: then something else than turns is going on, which does not take long.
        """
        turns = 0
        for agent in self.agents.values():
            if (asked := agent.busy_with()) is None or any(method != "session/prompt" or params["sessionId"] == self._usage_session for method, params in asked):
                return None
            turns += len(asked)
        if turns != self._prompting or self._importing or self._waking or any(future.done() for _, _, future in self._permissions.values()):
            return None
        if self.machines and not self.machines.may_leave():
            return None
        for request_id, (_, _, future) in self._permissions.items():
            self._questions[future]["_yond"] = request_id
        return {
            "agents": {id: state for id, agent in self.agents.items() if (state := agent.hand_over())},
            "loaded": self._loaded,
            "tokens": self.tokens,
        }

    def _take_over(self, before: dict) -> list[str]:
        """Returns the session of each turn that goes on."""
        self._loaded = {id: (generation, mark) for id, (generation, mark) in before["loaded"].items()}
        going_on = []
        for id, state in before["agents"].items():
            if id not in self.agents:
                log.warning("stopping %s, which is no longer set up", id)
                os.killpg(state["pid"], signal.SIGKILL)
                continue
            for _, params, answer in self.agents[id].adopt(state):
                session_id = params["sessionId"]
                message_id = params.get("messageId")
                going_on.append(session_id)
                if message_id:
                    self._pending_messages[session_id].append(message_id)
                self._prompting += 1
                self._keep(asyncio.create_task(self._finish(session_id, answer, message_id)))
        return going_on

    @property
    def is_working(self) -> bool:
        return self._prompting > 0

    async def run(self) -> None:
        watching = asyncio.create_task(self._watch_terminals())
        try:
            async with asyncio.TaskGroup() as running:
                for agent in self.agents.values():
                    running.create_task(agent.run())
                if self.machines:
                    running.create_task(self.machines.run())
        finally:
            watching.cancel()
            # The agent is gone, so the turns end now; let them write that down.
            await asyncio.gather(*self._tasks, return_exceptions=True)

    def _profile(self, session) -> Profile:
        if found := self.profiles.get(session["agent"]):
            return found
        raise AgentUnavailable("yondd is not set up for the agent that has this conversation.")

    def _agent(self, session) -> Agent:
        return self.agents[self._profile(session).id]

    def name(self, agent: str) -> str | None:
        """What people call it."""
        if not (profile := self.profiles.get(agent)):
            return None
        return profile.name or self.agents[agent].info.get("agentInfo", {}).get("name")

    def _look_for_terminals(self) -> set[str]:
        return {id for profile in self.profiles.values() for id in profile.terminals()}

    def _look_for_shells(self) -> dict[str, int]:
        found: dict[str, int] = {}
        for profile in self.profiles.values():
            found.update(profile.shells())
        for id in list(self._loaded):
            if id not in found and self._is_loaded(id) and (session := self.store.session(id)):
                if count := self._profile(session).session_shells(id, self._loaded_at.get(id)):
                    found[id] = count
        return found

    def _mark(self, session) -> str | None:
        return self._profile(session).marks(session["id"])

    # Reading

    def summary(self, id: str) -> dict | None:
        session = self.store.session(id)
        if not session:
            return None
        model, _, thinking = _model(json.loads(session["config"]))
        pending = self._pending_messages.get(id)
        return {
            "sessionId": id,
            "cwd": session["cwd"],
            "title": session["title"],
            "updatedAt": session["updated_at"],
            "_meta": {
                "lastSeq": self.store.last_seq(id),
                "running": session["open_turns"] > 0,
                "pendingPermissions": sum(owner == id for owner, _, _ in self._permissions.values()),
                **({"pendingMessages": list(pending)} if pending else {}),
                **({"terminal": True} if id in self._terminals else {}),
                **({"backgroundShells": shells} if (shells := self._shells.get(id, 0)) > 0 else {}),
                **({"updating": True} if id in self._importing else {}),
                **({"agent": agent} if (agent := self.name(session["agent"])) else {}),
                **({"model": model} if model else {}),
                **({"thinking": thinking} if thinking else {}),
                **({"coalesce": False} if not self._coalesces(session) else {}),
                **({"folder": self.sandbox.name(session["cwd"])} if self.sandbox and self._allows(session["cwd"]) else {}),
            },
        }

    async def list_sessions(self) -> list[dict]:
        """
        All sessions where the agents can work, including those started outside yond. Answers from memory for an agent
        that is down, or slow: then what else there is follows as changes.
        """
        self._check_terminals()
        for id in self.agents:
            if id not in self._syncing:
                self._syncing[id] = task = asyncio.create_task(self._sync(id))
                self._keep(task)
                task.add_done_callback(lambda _, id=id: self._syncing.pop(id, None))
        if self._syncing:
            await asyncio.wait(list(self._syncing.values()), timeout=LIST_WAIT)
        shown = [session for session in self.store.sessions() if session["agent"] in self.profiles and self._allows(session["cwd"])]
        return [summary for session in shown if (summary := self.summary(session["id"]))]

    async def _sync(self, id: str) -> None:
        """Gets the agent's list of sessions."""
        profile, agent = self.profiles[id], self.agents[id]
        version = profile.version() if profile.version else None
        if (version is not None and version == self._versions.get(id)) or not (agent.ready or profile.on_demand):
            return  # not worth starting it
        listed: set[str] = set()
        try:
            cursor = None
            while True:
                page = await agent.request("session/list", {"cursor": cursor} if cursor else {}, timeout=10)
                for found in page.get("sessions", []):
                    if found["sessionId"] == self._usage_session:
                        continue
                    listed.add(found["sessionId"])
                    before = self.store.session(found["sessionId"])
                    self.store.add_session(found["sessionId"], found["cwd"], id, title=found.get("title"), updated_at=found.get("updatedAt"))
                    after = self.store.session(found["sessionId"])
                    if after and (not before or tuple(before) != tuple(after)):
                        self._changed(found["sessionId"])
                cursor = page.get("nextCursor")
                if not cursor:
                    break
            self.store.forget_lost(id, listed)
            self._versions[id] = version
        except (RpcError, TimeoutError) as exc:
            log.warning("could not list the sessions of %s: %s", id, exc or "timeout")

    def _allows(self, cwd: str) -> bool:
        return not self.sandbox or self.sandbox.allows(cwd)

    def _require_allowed(self, cwd: str) -> None:
        if not self._allows(cwd):
            raise RpcError(rpc.INVALID_PARAMS, f"The agent may not work in {cwd}. Where it may is set in yondd's config.toml.")

    async def open(self, id: str) -> dict:
        """Makes sure the session's history is in the store and up to date, and describes the session."""
        async with self._locks[id]:
            session = self._require(id)
            try:
                if self._is_outdated(session) and (not session["imported"] or self._allows(session["cwd"])):
                    await self._import(id)
            except (RpcError, TimeoutError) as exc:
                if not session["imported"]:
                    raise
                log.warning("could not bring session %s up to date: %s", id, exc or "timeout")
        return {"session": self.summary(id), **json.loads(self._require(id)["config"])}

    def open_soon(self, id: str) -> dict | None:
        """As `open`, but with what we have now: the rest follows, as events. None if we have nothing."""
        session = self._require(id)
        if not session["imported"]:
            return None
        if self._is_outdated(session):
            self._keep(asyncio.create_task(self._open_quietly(id)))
        return {"session": self.summary(id), **json.loads(session["config"])}

    async def _open_quietly(self, id: str) -> None:
        try:
            await self.open(id)
        except RpcError:  # deleted meanwhile
            pass

    async def usage(self, id: str) -> list[dict]:
        """The limits that apply to the session's model. Empty if the agent does not tell."""
        session = self._require(id)
        if session["agent"] == "claude":
            return await self._ask_claude_limits(self._agent(session))
        _, model, _ = _model(json.loads(self._require(id)["config"]))
        if not model:  # not opened yet, or just now
            await self.open(id)
            _, model, _ = _model(json.loads(self._require(id)["config"]))
        if not model or self._agent(session) is not self.agent or not usage.supported(self.agent.info):
            return []
        async with self._usage_lock:
            if time.monotonic() >= self._usage_until:
                await self._open_usage_session()
                self._usage_said.clear()
                prompt = [{"type": "text", "text": usage.COMMAND}]
                await self.agent.request("session/prompt", {"sessionId": self._usage_session, "prompt": prompt}, timeout=20)
                self._usage = usage.parse("".join(self._usage_said))
                self._usage_until = time.monotonic() + USAGE_AGE
            return usage.of_model(self._usage, model)

    async def _ask_claude_limits(self, agent: Agent) -> list[dict]:
        """It can only ask with a session open, so otherwise this is as of the last time."""
        if agent.ready and any(self._is_loaded(id) for id in self._loaded if (one := self.store.session(id)) and one["agent"] == "claude"):
            try:
                self._keep_claude_limits(await agent.request("quota/status", {}, timeout=10))
            except (RpcError, TimeoutError) as exc:
                log.warning("could not ask for Claude's limits: %s", exc or "timeout")
        return [limit for limit in self._claude_limits if limit["resetsAt"] and limit["resetsAt"] > now()]

    def _keep_claude_limits(self, status: dict) -> None:
        if limits := claude.limits(status):
            self._claude_limits = limits
            self.store.set_meta("claude_limits", json.dumps(limits))

    def _on_notice(self, method: str, params: dict) -> None:
        if method == "quota/status_update":
            self._keep_claude_limits(params)

    async def _open_usage_session(self) -> None:
        if self._usage_generation == self.agent.generation:
            return
        params = {"cwd": "/tmp", "mcpServers": []}
        try:
            if not self._usage_session:
                raise RpcError(rpc.NOT_FOUND, "There is none yet.")
            await self.agent.request("session/resume", {"sessionId": self._usage_session, **params}, timeout=20)
        except RpcError:
            self._usage_session = (await self.agent.request("session/new", params, timeout=20))["sessionId"]
            self.store.set_meta("usage_session", self._usage_session)
        self._usage_generation = self.agent.generation

    async def wait_for_events(self, id: str, after: int) -> None:
        """Returns when there may be events after `after`, or the session is gone."""
        if self.store.last_seq(id) <= after:
            await self._new_events[id].wait()

    # Acting

    async def new_session(self, cwd: str, agent: str | None = None) -> dict:
        profile = self.profiles.get(agent) if agent else next(iter(self.profiles.values()))
        if not profile:
            raise RpcError(rpc.INVALID_PARAMS, f"No such agent: {agent}")
        asked = cwd
        if self.sandbox:
            cwd = os.path.normpath(self.sandbox.root / cwd)  # which leaves a full path as it is
        if not os.path.isabs(cwd) or not os.path.isdir(cwd):
            raise RpcError(rpc.INVALID_PARAMS, f"Not a folder on this computer: {asked}")
        self._require_allowed(cwd)
        servers, token = self._servers(None)
        answer = await self.agents[profile.id].request("session/new", {"cwd": cwd, "mcpServers": servers}, timeout=60)
        id = answer["sessionId"]
        if token:
            self.tokens[token] = id
        self.store.add_session(id, cwd, profile.id, imported=True)
        self.store.update_session(id, settings=profile.new)
        async with self._locks[id]:
            await self._has_opened(id, None, answer)
        self._changed(id)
        return await self.open(id)

    async def prompt(self, id: str, prompt: list[dict], message_id: str | None = None) -> dict:
        """
        Runs a turn and returns how it ended. The turn does not depend on the caller: cancelling this leaves it
        running. A prompt sent during a turn goes to the agent as well, which works it into what it is doing.
        Raises only if the prompt was not recorded. One that already was, by its message id, is not run again.
        """
        task = asyncio.create_task(self._prompt(id, prompt, message_id))
        self._keep(task)
        return await asyncio.shield(task)

    async def _prompt(self, id: str, prompt: list[dict], message_id: str | None) -> dict:
        self._prompting += 1
        try:
            self._require(id)
            if message_id and self.store.has_message(id, message_id):
                return {}
            await self._load(id)
            if message_id and self.store.has_message(id, message_id):  # sent twice at once
                return {}
            message_id = message_id or str(uuid.uuid4())
            for block in prompt:  # the agent does not echo these
                update = {"sessionUpdate": "user_message_chunk", "messageId": message_id, "content": block}
                self._append(id, machines.note_from_user_message(update, message_id) or update)
            self._pending_messages[id].append(message_id)
            self._count_turn(id, +1)
            self._prompting += 1  # which `_finish` takes back
            asked = self._agent(self._require(id)).request("session/prompt", {"sessionId": id, "prompt": prompt}, tag=message_id)
        finally:
            self._prompting -= 1
        return await self._finish(id, asked, message_id)

    async def _finish(self, id: str, asked: Awaitable[dict], message_id: str | None = None) -> dict:
        """Waits for the end of a turn, and writes it down."""
        ended: dict = {"stopReason": "interrupted"}
        try:
            answer = await asked
            ended = {"stopReason": answer.get("stopReason")}
            return answer
        except RpcError as exc:
            if exc.code == SIGNED_OUT and self._require(id)["agent"] == "claude":
                exc = RpcError(exc.code, "Claude is not signed in here. Run `yondd login` on the computer, then try again.")
                self._keep(asyncio.create_task(self.agents["claude"].restart()))  # so that it looks again
            ended = {"stopReason": "interrupted" if isinstance(exc, AgentUnavailable) else "error", "error": exc.to_json()}
            return ended
        finally:
            self._prompting -= 1
            self._usage_until = 0.0
            if message_id and id in self._pending_messages:
                try:
                    self._pending_messages[id].remove(message_id)
                except ValueError:
                    pass
                if not self._pending_messages[id]:
                    del self._pending_messages[id]
            if self.store.session(id):
                event = {"sessionUpdate": "_yond/turn_ended", **ended}
                if message_id:
                    event["messageId"] = message_id
                self._append(id, event)
                self._keep_mark(id)
                self._count_turn(id, -1)
                if ended.get("stopReason") == "end_turn" and self.machines:
                    self.machines.turn_ended(id)

    async def cancel(self, id: str) -> None:
        self._require(id)
        self._cancel_permissions(id)
        if self._is_loaded(id):
            await self._agent(self._require(id)).notify("session/cancel", {"sessionId": id})

    async def options(self, id: str) -> dict:
        """The model and other settings, with what there is to choose from."""
        if not json.loads(self._require(id)["config"]).get("configOptions"):
            await self.open(id)
        if not json.loads(self._require(id)["config"]).get("configOptions"):  # the agent can read a session without opening it
            try:
                await self._load(id)
            except RpcError as exc:
                if exc.code != rpc.IN_USE:
                    raise
        session = self._require(id)
        ours = [
            {
                "id": ACCEPT_ALL,
                "name": "Accept all tool calls",
                "type": "select",
                "currentValue": "on" if self._accepts_all(session) else "off",
                "options": [{"value": "off", "name": "Off"}, {"value": "on", "name": "On"}],
            },
            {
                "id": COALESCE,
                "name": "Group consecutive tool calls",
                "type": "select",
                "currentValue": "on" if self._coalesces(session) else "off",
                "options": [{"value": "off", "name": "Off"}, {"value": "on", "name": "On"}],
            },
        ]
        return {"configOptions": [*(json.loads(session["config"]).get("configOptions") or []), *ours]}

    def _accepts_all(self, session) -> bool:
        return json.loads(session["settings"]).get(ACCEPT_ALL) == "on"

    def _coalesces(self, session) -> bool:
        return json.loads(session["settings"]).get(COALESCE, "on") != "off"

    def _set_accept_all(self, id: str, value: str) -> None:
        if value not in ("on", "off"):
            raise RpcError(rpc.INVALID_PARAMS, f"Not one of the choices: {value}")
        self.store.update_session(id, settings=json.loads(self._require(id)["settings"]) | {ACCEPT_ALL: value})
        if value == "on":
            for owner, options, future in self._permissions.values():
                if owner == id and not future.done() and "_ours" not in self._questions[future] and (outcome := _acceptance(options)):
                    future.set_result(outcome)

    def _set_coalesce(self, id: str, value: str) -> None:
        if value not in ("on", "off"):
            raise RpcError(rpc.INVALID_PARAMS, f"Not one of the choices: {value}")
        self.store.update_session(id, settings=json.loads(self._require(id)["settings"]) | {COALESCE: value})
        self._changed(id)

    async def set_option(self, id: str, option: str, value: str) -> dict:
        """Changes a setting, for as long as the session exists."""
        if option == ACCEPT_ALL:
            self._set_accept_all(id, value)
            return await self.options(id)
        if option == COALESCE:
            self._set_coalesce(id, value)
            return await self.options(id)
        await self._load(id)
        async with self._locks[id]:
            await self._set_option(id, option, value)
            now_set = _values(json.loads(self._require(id)["config"]))
            chosen = json.loads(self._require(id)["settings"]) | {option: value}
            # Another model may not have the same levels.
            self.store.update_session(id, settings={name: now_set.get(name, each) for name, each in chosen.items()})
        self._changed(id)
        return await self.options(id)

    async def _set_option(self, id: str, option: str, value: str) -> None:
        answer = await self._agent(self._require(id)).request("session/set_config_option", {"sessionId": id, "configId": option, "value": value}, timeout=30)
        self._keep_config(id, answer)

    async def _has_opened(self, id: str, mark: str | None, answer: dict) -> None:
        """The running agent has the session now, with settings of its own. Brings back what was chosen."""
        session = self._require(id)
        self._loaded[id] = (self._agent(session).generation, mark)
        self._loaded_at[id] = int(time.time() * 1000)
        self._keep_config(id, answer)
        chosen = self._profile(session).default | json.loads(session["settings"])
        for option in sorted(chosen, key=lambda name: ORDER.index(name) if name in ORDER else len(ORDER)):
            config = json.loads(self._require(id)["config"])
            if _values(config).get(option) == chosen[option] or chosen[option] not in _choices(config, option):
                continue
            try:
                await self._set_option(id, option, chosen[option])
            except (RpcError, TimeoutError) as exc:
                log.warning("could not set %s of session %s: %s", option, id, exc or "timeout")

    async def picture_bytes(self, id: str, *, path: str | None = None, blob: str | None = None, height: int | None = None) -> tuple[str, bytes]:
        """One of the session's own pictures, or a file, as `(mime_type, bytes)`."""
        session = self._require(id)
        self._require_allowed(session["cwd"])
        data = self.store.blob(id, blob) if blob else None
        if blob and data is None:
            raise pictures.NoPicture("The picture is no longer there.")
        if height is not None:
            height = int(height)
        box, profile = self.sandbox, self._profile(session)
        folders = [*([box.root, *box.pictures] if box else [Path(session["cwd"])]), *profile.folder(id)]
        tmp = box.tmp(profile.home()) if box else None

        def work() -> tuple[str, bytes]:
            found = data if data is not None else pictures.read(str(path), session["cwd"], folders, tmp)
            return pictures.prepare(found, height)

        async with self._decoders:
            return await asyncio.to_thread(work)

    async def picture(self, id: str, *, path: str | None = None, blob: str | None = None, height: int | None = None) -> dict:
        """One of the session's own pictures, or a file, if it is where the agent may work or we are told to show from."""
        mime_type, result = await self.picture_bytes(id, path=path, blob=blob, height=height)
        return {"mimeType": mime_type, "data": base64.b64encode(result).decode()}

    def answer_permission(self, id: str, request_id: str, option_id: str) -> None:
        owner, options, future = self._permissions.get(request_id, (None, [], None))
        if owner != id or future is None or future.done():
            raise RpcError(rpc.NOT_FOUND, "This request has already been answered or has ended.")
        if option_id not in [option.get("optionId") for option in options]:
            raise RpcError(rpc.INVALID_PARAMS, f"Not one of the options: {option_id}")
        future.set_result({"outcome": "selected", "optionId": option_id})

    def rename(self, id: str, title: str) -> dict:
        """Gives a session a title of the user's own, which the agent does not overwrite."""
        self._require(id)
        cleaned = " ".join(title.splitlines()).strip()
        if not cleaned:
            raise RpcError(rpc.INVALID_PARAMS, "Title cannot be empty.")
        self.store.update_session(id, title=cleaned, title_custom=1)
        self._changed(id)
        return {"session": self.summary(id)}

    async def delete(self, id: str) -> None:
        """Forgets a session. The agent keeps its own copy, which it has no way to delete, but it is never shown again."""
        await self.cancel(id)
        session = self._require(id)
        was_loaded = self._is_loaded(id)
        self.store.delete_session(id)
        self._compactions.pop(id, None)
        self._pending_messages.pop(id, None)
        if self.machines:
            self.machines.forget(id)
        if was_loaded:
            await self._close(session)
        self._wake(id)
        self._changed(id)

    # Internals

    async def _watch_terminals(self) -> None:
        while True:
            await asyncio.sleep(TERMINALS_CHECK)
            if self.listeners:
                self._check_terminals()

    def _check_terminals(self) -> None:
        before, self._terminals = self._terminals, self._look_for_terminals()
        before_shells, self._shells = self._shells, self._look_for_shells()
        changed_shells = {id for id in set(before_shells) | set(self._shells) if before_shells.get(id, 0) != self._shells.get(id, 0)}
        for id in (before ^ self._terminals) | changed_shells:
            if self.store.session(id):
                self._changed(id)
                if id in (before - self._terminals) and id in self._new_events:  # somebody is looking at it
                    self._keep(asyncio.create_task(self.open(id)))

    def _require(self, id: str):
        if session := self.store.session(id):
            return session
        raise RpcError(rpc.NOT_FOUND, f"No such session: {id}")

    def _is_loaded(self, id: str) -> bool:
        if id not in self._loaded or not (session := self.store.session(id)):
            return False
        agent = self._agent(session)
        return agent.ready and self._loaded[id][0] == agent.generation

    async def _close(self, session) -> None:
        """Has the agent put the session away."""
        self._loaded.pop(session["id"], None)
        self._loaded_at.pop(session["id"], None)
        try:
            await self._agent(session).request("session/close", {"sessionId": session["id"]}, timeout=10)
        except (RpcError, TimeoutError) as exc:
            log.warning("could not close session: %s", exc or "timeout")

    def _is_outdated(self, session) -> bool:
        """Whether the conversation has gone on without us."""
        if not session["imported"]:
            return True
        mark = self._mark(session)
        return not session["open_turns"] and mark is not None and mark != session["mark"]

    def _compact_stored(self) -> None:
        """Once, for what comes from before we did so with everything."""
        if self.store.get_meta("compact"):
            return
        for session in self.store.sessions():
            updates = [json.loads(event["data"]) for event in self.store.events(session["id"], 0, -1)]
            smaller = [compact(update) for update in updates]
            if smaller != updates:
                self.store.replace_events(session["id"], [update for update in smaller if update.get("sessionUpdate") != "_yond/history_replaced"])
        self.store.set_meta("compact", "1")
        self.store.db.execute("VACUUM")

    def _migrate_compactions(self) -> None:
        """Once, for Claude summaries stored as user messages before we asked for compaction updates."""
        if self.store.get_meta("compactions"):
            return
        for session in self.store.sessions():
            if session["agent"] != "claude":
                continue
            updates = [json.loads(event["data"]) for event in self.store.events(session["id"], 0, -1)]
            fixed = [claude.compaction_from_user_message(update) or update for update in updates]
            if fixed != updates:
                self.store.replace_events(session["id"], [update for update in fixed if update.get("sessionUpdate") != "_yond/history_replaced"])
        self.store.set_meta("compactions", "1")

    def _migrate_machine_notes(self) -> None:
        """Once, for our notes about cloud machines stored as if the user had written them."""
        if self.store.get_meta("machine_notes"):
            return
        for session in self.store.sessions():
            updates = [json.loads(event["data"]) for event in self.store.events(session["id"], 0, -1)]
            fixed = [machines.note_from_user_message(update, f"machine-note-{i}") or update for i, update in enumerate(updates)]
            if fixed != updates:
                self.store.replace_events(session["id"], [update for update in fixed if update.get("sessionUpdate") != "_yond/history_replaced"])
        self.store.set_meta("machine_notes", "1")

    def _keep_mark(self, id: str) -> None:
        """After a turn of ours: what the agent has now is what we have. Unless a terminal may have had a hand in it."""
        if id in self._look_for_terminals():
            return
        mark = self._mark(self._require(id))
        self.store.update_session(id, mark=mark)
        if id in self._loaded:
            self._loaded[id] = (self._loaded[id][0], mark)

    async def _load(self, id: str) -> None:
        """Opens the session in the running agent process, to go on with it."""
        async with self._locks[id]:
            session = self._require(id)
            self._require_allowed(session["cwd"])
            self._check_terminals()
            if id in self._terminals:
                raise RpcError(rpc.IN_USE, "This conversation is open in a terminal. Close it there to go on with it here.")
            if self._is_loaded(id):
                mark = self._mark(session)
                if session["open_turns"] or mark is None or mark == self._loaded[id][1]:
                    return
                if self._profile(session).reads:
                    await self._close(session)
                elif any(each["open_turns"] for each in self.store.sessions() if each["agent"] == session["agent"]):
                    raise RpcError(
                        rpc.IN_USE,
                        "This conversation has gone on in a terminal. To catch up, the agent has to restart, but it is working on another one.",
                    )
                else:
                    log.info("restarting the agent, since session %s has gone on in a terminal", id)
                    await self._agent(session).restart()
            if self._is_outdated(session):
                await self._import(id)
            if not self._is_loaded(id):
                mark = self._mark(session)
                answer = await self._agent(session).request("session/resume", self._params(session, ours=True), timeout=120)
                await self._has_opened(id, mark, answer)

    async def _import(self, id: str) -> None:
        """Gets the session's history from the agent, in place of what we have."""
        session = self._require(id)
        self._require_allowed(session["cwd"])
        mark = self._mark(session)
        profile, agent = self._profile(session), self._agent(session)
        ours, answer = False, {}
        if profile.reads and self._is_loaded(id):
            await self._close(session)
        self._importing[id] = got = _Import()
        self._changed(id)
        try:
            if profile.write_end and session["imported"] and session["mark"] and await self._import_end(session, got):
                self.store.update_session(id, mark=mark)
                self._wake(id)
                return
            self._importing[id] = got = _Import()  # of all of it, from here on
            # An agent process that has had it once does not look again, and one that has it now would be outdated soon.
            if profile.reads:
                await agent.request("_session/read", {"sessionId": id}, timeout=300)
            elif self._is_loaded(id) or id in self._look_for_terminals():
                answer = await self._ask_new_agent(profile, "session/load", self._params(session))
            else:
                answer = await agent.request("session/load", self._params(session, ours=True), timeout=300)  # replays every update
                ours = True
            known = [json.loads(event["data"]) for event in self.store.events(id, 0, -1)]
            updates = without_repeats(got.updates) if profile.reads else got.updates
            self.store.replace_events(id, pictures.carry_over(known, updates))
            self._keep_questions(id)
            for blob, data in got.blobs:
                self.store.add_blob(id, blob, data)
        except TimeoutError:
            raise AgentUnavailable("The agent took too long to load the conversation.") from None
        finally:
            del self._importing[id]
            self._compactions.pop(id, None)
            self._changed(id)
        self.store.update_session(id, imported=1, mark=mark)
        if ours:
            await self._has_opened(id, mark, answer)
        elif not json.loads(self._require(id)["settings"]).keys() - {ACCEPT_ALL}:  # or it would seem to have another agent's
            self._keep_config(id, answer)
        self._wake(id)
        self._changed(id)

    async def _import_end(self, session, got: _Import) -> bool:
        """Adds only what is new, if the agent can tell that and it fits what we have. Reading all can take long."""
        id, profile = session["id"], self._profile(session)
        if not self.sandbox:  # then the agent would look in the real home folder
            return False
        reader = replace(profile, home=profile.end_home)
        written = await asyncio.to_thread(profile.write_end, id, session["mark"], self.sandbox.private(reader.home()))
        if not written:
            return False
        file, cwd = written
        try:
            await self._ask_new_agent(reader, "_session/read", {"sessionId": id, **({"cwd": cwd} if cwd else {})}, timeout=30)
        except (RpcError, TimeoutError) as exc:
            log.warning("could not read the end of session %s: %s", id, exc or "timeout")
            return False
        finally:
            file.unlink()
        end = without_repeats(got.updates)
        known = [json.loads(event["data"]) for event in self.store.events(id, self.store.last_seq(id) - len(end), -1)]
        new = what_follows(known, pictures.carry_over(known, end))
        if new is None:
            log.info("reading all of session %s, since its end does not follow what we have", id)
            return False
        for blob, data in got.blobs:
            self.store.add_blob(id, blob, data)
        self.store.append_all(id, new)
        return True

    async def _ask_new_agent(self, profile: Profile, method: str, params: dict, timeout: float = 300) -> dict:
        agent = self._new_agent(profile)
        running = asyncio.create_task(agent.run())
        try:
            return await agent.request(method, params, timeout=timeout)
        finally:
            running.cancel()
            await asyncio.gather(running, return_exceptions=True)

    def _params(self, session, ours: bool = False) -> dict:
        """`ours` if it is to go on with it, so that it needs its tools."""
        return {"sessionId": session["id"], "cwd": session["cwd"], "mcpServers": self._servers(session["id"])[0] if ours else []}

    def _servers(self, id: str | None) -> tuple[list[dict], str | None]:
        """What an agent is told of our MCP server, for one conversation, and the token in it."""
        if not self.machines or not self.mcp_url:
            return [], None
        self.tokens = {token: owner for token, owner in self.tokens.items() if owner != id or id is None}
        token = secrets.token_urlsafe(32)
        self.tokens[token] = id
        headers = [{"name": "Authorization", "value": f"Bearer {token}"}]
        return [{"type": "http", "name": machines.SERVER, "url": self.mcp_url, "headers": headers}], token

    async def _ask_about_machine(self, id: str, title: str, request_id: str) -> bool:
        if not self.store.session(id):
            return False
        options = [{"optionId": "yes", "name": "Start it", "kind": "allow_once"}, {"optionId": "no", "name": "No", "kind": "reject_once"}]
        call = {"toolCallId": request_id, "title": title, "kind": "other"}
        outcome = await self._ask(id, {"toolCall": call, "options": options, "_ours": True}, request_id)
        return outcome.get("optionId") == "yes"

    def _wake_for_machine(self, id: str, text: str) -> bool:
        """Continues a conversation that stopped waiting before its machine was approved or ready."""
        session = self.store.session(id)
        if not session or session["open_turns"] or id in self._waking or id in self._look_for_terminals():
            return False
        self._waking.add(id)
        self._keep(asyncio.create_task(self._prompt_for_machine(id, text)))
        return True

    async def _prompt_for_machine(self, id: str, text: str) -> None:
        try:
            await self.prompt(id, [{"type": "text", "text": text}])
        except RpcError as exc:
            log.warning("could not resume session %s for its machine: %s", id, exc)
        finally:
            self._waking.discard(id)

    def _keep_config(self, id: str, answer: dict) -> None:
        if found := {key: answer[key] for key in CONFIG_KEYS if answer.get(key)}:
            self.store.update_session(id, config=json.loads(self._require(id)["config"]) | found)

    def _on_update(self, id: str, update: dict) -> None:
        if id == self._usage_session:
            if update.get("sessionUpdate") == "agent_message_chunk":
                self._usage_said.append(update["content"].get("text", ""))
            return
        session = self.store.session(id)
        if not session:
            return
        kind = update.get("sessionUpdate")
        if kind in ("compaction_update", "compaction_summary_chunk"):
            tracker = self._importing[id].compactions if id in self._importing else self._compactions[id]
            if not (update := tracker.apply(update)):
                return
        elif kind == "user_message_chunk" and session["agent"] == "claude":
            if converted := claude.compaction_from_user_message(update):
                update = converted
        if kind == "user_message_chunk":
            # By its place, so that it is the same each time that we import the history.
            note = f"machine-note-{len(self._importing[id].updates)}" if id in self._importing else str(uuid.uuid4())
            update = machines.note_from_user_message(update, note) or update
        match update.get("sessionUpdate"):
            case "session_info_update":
                if update.get("title") and not session["title_custom"]:
                    self.store.update_session(id, title=update["title"])
                    self._changed(id)
            case "config_option_update":
                self._keep_config(id, update)
                self._changed(id)
            case "available_commands_update" | "current_mode_update" | "cursor_update":
                pass  # the first is long, and no client shows it yet; the second is among the options too
            case _ if id in self._importing:
                got = self._importing[id]
                got.updates.append(pictures.detach(compact(update), got.keep))
            case _ if session["imported"]:
                self._append(id, update)

    async def _on_request(self, method: str, params: dict) -> dict:
        if method != "session/request_permission":
            log.warning("unsupported agent request: %s", method)
            raise RpcError(rpc.METHOD_NOT_FOUND, f"Not supported: {method}")
        before = params.pop("_yond", None)  # the request's id, if the hub before us has asked already
        id, request_id = params["sessionId"], before or str(uuid.uuid4())
        session, options = self.store.session(id), params.get("options", [])
        if not session:
            return {"outcome": {"outcome": "cancelled"}}
        asks_twice = self.machines and machines.is_ours(params.get("toolCall") or {})  # we ask about what matters ourselves
        if (asks_twice or self._accepts_all(session)) and (outcome := _acceptance(options)):
            return {"outcome": outcome}  # the call itself is among the events
        return {"outcome": await self._ask(id, params, request_id)}

    async def _ask(self, id: str, params: dict, request_id: str) -> dict:
        """Has the user choose one of the options, and returns the outcome."""
        options = params.get("options", [])
        future = asyncio.get_running_loop().create_future()
        self._permissions[request_id] = (id, options, future)
        self._questions[future] = params
        self._keep_questions(id)
        self._changed(id)
        outcome = {"outcome": "cancelled"}
        try:
            outcome = await future  # for as long as it takes; cancelled if the agent dies
        finally:
            del self._permissions[request_id], self._questions[future]
            if self.store.session(id):
                self._append(id, {"sessionUpdate": "_yond/permission_resolved", "requestId": request_id, "outcome": outcome})
                self._changed(id)
        return outcome

    def _keep_questions(self, id: str) -> None:
        """Sees to it that what waits for an answer is among the events, or no client could show it. The agent's history does not have it."""
        for request_id, (owner, options, future) in self._permissions.items():
            if owner == id and not future.done() and not self.store.has_question(id, request_id):
                call = self._questions[future].get("toolCall")
                self._append(id, {"sessionUpdate": "_yond/permission_requested", "requestId": request_id, "toolCall": call, "options": options})

    def _cancel_permissions(self, id: str) -> None:
        for owner, _, future in self._permissions.values():
            if owner == id and not future.done():
                future.set_result({"outcome": "cancelled"})

    def _slim(self, id: str, update: dict) -> dict:
        return pictures.detach(compact(update), lambda blob, data: self.store.add_blob(id, blob, data))

    def _append(self, id: str, update: dict) -> None:
        self.store.append(id, self._slim(id, update))
        self._wake(id)

    def _wake(self, id: str) -> None:
        """Wakes everyone waiting now; later waiters get a fresh event."""
        if event := self._new_events.pop(id, None):
            event.set()

    def _count_turn(self, id: str, change: int) -> None:
        if change > 0:
            self._waking.discard(id)
        self.store.update_session(id, open_turns=self._require(id)["open_turns"] + change, updated_at=now())
        self._changed(id)

    def _changed(self, id: str) -> None:
        if (session := self.store.session(id)) and not self._allows(session["cwd"]):
            return  # nobody has it in their list
        for listener in list(self.listeners):
            listener(id)

    def _on_agent_state(self) -> None:
        for listener in list(self.listeners):
            listener(None)

    def _keep(self, task: asyncio.Task) -> None:
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)
        task.add_done_callback(lambda done: done.cancelled() or done.exception())  # reported to the caller, if still there


def _acceptance(options: list[dict]) -> dict | None:
    """To allow it this once. None if there is more than one way to, since then it is for the user to choose."""
    ways = [option["optionId"] for option in options if option.get("kind") == "allow_once"]
    return {"outcome": "selected", "optionId": ways[0]} if len(ways) == 1 else None


def _values(config: dict) -> dict[str, str]:
    """What is set, by option id."""
    return {option["id"]: option.get("currentValue") for option in config.get("configOptions") or []}


def _choices(config: dict, id: str) -> list[str]:
    return [choice["value"] for option in config.get("configOptions") or [] if option["id"] == id for choice in option.get("options", [])]


def _model(config: dict) -> tuple[str | None, str | None, str | None]:
    """The model's name and id, and the name of its thinking level."""
    chosen = {}
    for option in config.get("configOptions") or []:
        value = option.get("currentValue")
        name = next((each["name"] for each in option.get("options", []) if each.get("value") == value), value)
        chosen[option.get("category")] = (name, value)
    if "model" in chosen:
        return *chosen["model"], chosen.get("thought_level", (None,))[0]
    models = config.get("models") or {}
    id = models.get("currentModelId")
    return next((each["name"] for each in models.get("availableModels", []) if each.get("modelId") == id), id), id, None


def spawn(tasks: set[asyncio.Task], coroutine: Coroutine) -> asyncio.Task:
    task = asyncio.create_task(coroutine)
    tasks.add(task)
    task.add_done_callback(tasks.discard)
    return task
