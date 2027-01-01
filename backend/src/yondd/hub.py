"""
The sessions: what happens in them is written to the store as numbered events, which clients read.

An event is an ACP session/update, or one of our own:
    _yond/turn_ended            stopReason, or error
    _yond/permission_requested  requestId, toolCall, options
    _yond/permission_resolved   requestId, outcome
    _yond/history_replaced      what came before no longer counts: the conversation has gone on elsewhere
"""

import asyncio
import base64
import json
import logging
import os
import time
import uuid
from collections import defaultdict
from collections.abc import Callable, Coroutine
from pathlib import Path

from . import pictures, rpc, usage
from .agent import Agent, AgentUnavailable
from .diffs import compact
from .rpc import RpcError
from .sandbox import Sandbox, scope_sockets
from .store import Store, now
from .terminals import agent_folder, fingerprint, open_sessions

log = logging.getLogger("yondd.hub")

CONFIG_KEYS = ("models", "modes", "configOptions")
USAGE_AGE = 30.0  # seconds for which an answer about the quota will do
TERMINALS_CHECK = 2.0  # seconds; only while a client is connected
NAMES = {"agy": "Antigravity"}  # what people call the agents, by program
AUTO_ACCEPT = {"mode": "accept-edits"}  # what new sessions start with, if the agent has it
ACCEPT_ALL = "_yond/accept_all"  # a setting of our own: we answer the agent's permission requests ourselves
ORDER = ("model", "thought_level", "mode")  # which levels there are depends on the model


class Hub:
    def __init__(
        self,
        store: Store,
        command: list[str],
        *,
        sandbox: Sandbox | None = None,
        terminals: Callable[[], set[str]] = open_sessions,
        marks: Callable[[str], str | None] = fingerprint,
        **agent_options,
    ):
        self.store = store
        self.sandbox = sandbox
        self._agent_name = NAMES.get(os.path.basename(command[0]))
        if sandbox:
            command = sandbox.command(command)
            agent_options["before_exec"] = scope_sockets
        self.agent = Agent(command, on_update=self._on_update, on_request=self._on_request, on_state=self._on_agent_state, **agent_options)
        self.listeners: set[Callable[[str | None], None]] = set()  # called with a session id, or None for the agent
        self._loaded: dict[str, tuple[int, str | None]] = {}  # session id -> the agent generation that has it, and as of which mark
        self._importing: dict[str, list[dict]] = {}  # session id -> what has come of its history
        self._mark = marks
        self._new_agent = lambda: Agent(command, on_update=self._on_update, on_request=self._on_request, **agent_options)
        self._locks: defaultdict[str, asyncio.Lock] = defaultdict(asyncio.Lock)
        self._new_events: defaultdict[str, asyncio.Event] = defaultdict(asyncio.Event)
        self._permissions: dict[str, tuple[str, list[dict], asyncio.Future]] = {}
        self._tasks: set[asyncio.Task] = set()
        self._look_for_terminals = terminals
        self._terminals: set[str] = set()  # the sessions open in one
        # The quota is asked for in a session of its own, which nobody gets to see.
        self._usage_session: str | None = store.get_meta("usage_session")
        self._usage_generation = -1  # of the agent that has it open
        self._usage_said: list[str] = []
        self._usage: dict[str, list[dict]] = {}
        self._usage_until = 0.0
        self._usage_lock = asyncio.Lock()
        self._decoders = asyncio.Semaphore(2)  # large pictures take much memory
        self._compact_stored()
        # Turns that were running when the daemon last stopped.
        for session in store.sessions():
            if session["open_turns"]:
                store.append(session["id"], {"sessionUpdate": "_yond/turn_ended", "stopReason": "interrupted"})
                store.update_session(session["id"], open_turns=0)
                self._keep_mark(session["id"])

    async def run(self) -> None:
        watching = asyncio.create_task(self._watch_terminals())
        try:
            await self.agent.run()
        finally:
            watching.cancel()
            # The agent is gone, so the turns end now; let them write that down.
            await asyncio.gather(*self._tasks, return_exceptions=True)

    # Reading

    def summary(self, id: str) -> dict | None:
        session = self.store.session(id)
        if not session:
            return None
        model, _, thinking = _model(json.loads(session["config"]))
        return {
            "sessionId": id,
            "cwd": session["cwd"],
            "title": session["title"],
            "updatedAt": session["updated_at"],
            "_meta": {
                "lastSeq": self.store.last_seq(id),
                "running": session["open_turns"] > 0,
                "pendingPermissions": sum(owner == id for owner, _, _ in self._permissions.values()),
                **({"terminal": True} if id in self._terminals else {}),
                **({"agent": agent} if (agent := self._agent_name or self.agent.info.get("agentInfo", {}).get("name")) else {}),
                **({"model": model} if model else {}),
                **({"thinking": thinking} if thinking else {}),
                **({"folder": self.sandbox.name(session["cwd"])} if self.sandbox and self._allows(session["cwd"]) else {}),
            },
        }

    async def list_sessions(self) -> list[dict]:
        """
        All sessions where the agent can work, including those started outside yond. Answers from memory if the agent
        is down.
        """
        self._check_terminals()
        if self.agent.ready:
            try:
                cursor = None
                while True:
                    page = await self.agent.request("session/list", {"cursor": cursor} if cursor else {}, timeout=10)
                    for found in page.get("sessions", []):
                        if found["sessionId"] == self._usage_session:
                            continue
                        self.store.add_session(found["sessionId"], found["cwd"], title=found.get("title"), updated_at=found.get("updatedAt"))
                    cursor = page.get("nextCursor")
                    if not cursor:
                        break
            except (RpcError, TimeoutError) as exc:
                log.warning("could not list the agent's sessions: %s", exc or "timeout")
        shown = [session for session in self.store.sessions() if self._allows(session["cwd"])]
        return [summary for session in shown if (summary := self.summary(session["id"]))]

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

    async def usage(self, id: str) -> list[dict]:
        """The limits that apply to the session's model. Empty if the agent does not tell."""
        _, model, _ = _model(json.loads(self._require(id)["config"]))
        if not model:  # not opened yet, or just now
            await self.open(id)
            _, model, _ = _model(json.loads(self._require(id)["config"]))
        if not model or not usage.supported(self.agent.info):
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

    async def new_session(self, cwd: str) -> dict:
        asked = cwd
        if self.sandbox:
            cwd = os.path.normpath(self.sandbox.root / cwd)  # which leaves a full path as it is
        if not os.path.isabs(cwd) or not os.path.isdir(cwd):
            raise RpcError(rpc.INVALID_PARAMS, f"Not a folder on this computer: {asked}")
        self._require_allowed(cwd)
        answer = await self.agent.request("session/new", {"cwd": cwd, "mcpServers": []}, timeout=60)
        id = answer["sessionId"]
        self.store.add_session(id, cwd, imported=True)
        self.store.update_session(id, settings=AUTO_ACCEPT)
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
        self._require(id)
        if message_id and self.store.has_message(id, message_id):
            return {}
        await self._load(id)
        if message_id and self.store.has_message(id, message_id):  # sent twice at once
            return {}
        message_id = message_id or str(uuid.uuid4())
        for block in prompt:  # the agent does not echo these
            self._append(id, {"sessionUpdate": "user_message_chunk", "messageId": message_id, "content": block})
        self._count_turn(id, +1)
        ended: dict = {"stopReason": "interrupted"}
        try:
            answer = await self.agent.request("session/prompt", {"sessionId": id, "prompt": prompt})
            ended = {"stopReason": answer.get("stopReason")}
            return answer
        except RpcError as exc:
            ended = {"stopReason": "interrupted" if isinstance(exc, AgentUnavailable) else "error", "error": exc.to_json()}
            return ended
        finally:
            self._usage_until = 0.0
            if self.store.session(id):
                self._append(id, {"sessionUpdate": "_yond/turn_ended", **ended})
                self._keep_mark(id)
                self._count_turn(id, -1)

    async def cancel(self, id: str) -> None:
        self._require(id)
        self._cancel_permissions(id)
        if self._is_loaded(id):
            await self.agent.notify("session/cancel", {"sessionId": id})

    async def options(self, id: str) -> dict:
        """The model and other settings, with what there is to choose from."""
        if not json.loads(self._require(id)["config"]).get("configOptions"):
            await self.open(id)
        session = self._require(id)
        ours = {
            "id": ACCEPT_ALL,
            "name": "Accept all tool calls",
            "type": "select",
            "currentValue": "on" if self._accepts_all(session) else "off",
            "options": [{"value": "off", "name": "Off"}, {"value": "on", "name": "On"}],
        }
        return {"configOptions": [*(json.loads(session["config"]).get("configOptions") or []), ours]}

    def _accepts_all(self, session) -> bool:
        return json.loads(session["settings"]).get(ACCEPT_ALL) == "on"

    def _set_accept_all(self, id: str, value: str) -> None:
        if value not in ("on", "off"):
            raise RpcError(rpc.INVALID_PARAMS, f"Not one of the choices: {value}")
        self.store.update_session(id, settings=json.loads(self._require(id)["settings"]) | {ACCEPT_ALL: value})
        if value == "on":
            for owner, options, future in self._permissions.values():
                if owner == id and not future.done() and (outcome := _acceptance(options)):
                    future.set_result(outcome)

    async def set_option(self, id: str, option: str, value: str) -> dict:
        """Changes a setting, for as long as the session exists."""
        if option == ACCEPT_ALL:
            self._set_accept_all(id, value)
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
        answer = await self.agent.request("session/set_config_option", {"sessionId": id, "configId": option, "value": value}, timeout=30)
        self._keep_config(id, answer)

    async def _has_opened(self, id: str, mark: str | None, answer: dict) -> None:
        """The running agent has the session now, with settings of its own. Brings back what was chosen."""
        self._loaded[id] = (self.agent.generation, mark)
        self._keep_config(id, answer)
        chosen = json.loads(self._require(id)["settings"])
        for option in sorted(chosen, key=lambda name: ORDER.index(name) if name in ORDER else len(ORDER)):
            config = json.loads(self._require(id)["config"])
            if _values(config).get(option) == chosen[option] or chosen[option] not in _choices(config, option):
                continue
            try:
                await self._set_option(id, option, chosen[option])
            except (RpcError, TimeoutError) as exc:
                log.warning("could not set %s of session %s: %s", option, id, exc or "timeout")

    async def picture(self, id: str, *, path: str | None = None, blob: str | None = None, height: int | None = None) -> dict:
        """One of the session's own pictures, or a file, if it is where the agent may work or we are told to show from."""
        session = self._require(id)
        self._require_allowed(session["cwd"])
        data = self.store.blob(id, blob) if blob else None
        if blob and data is None:
            raise pictures.NoPicture("The picture is no longer there.")
        if height is not None:
            height = int(height)
        box = self.sandbox
        folders = [*([box.root, *box.pictures] if box else [Path(session["cwd"])]), *agent_folder(id)]

        def work() -> tuple[str, bytes]:
            found = data if data is not None else pictures.read(str(path), session["cwd"], folders, box.tmp if box else None)
            return pictures.prepare(found, height)

        async with self._decoders:
            mime_type, result = await asyncio.to_thread(work)
        return {"mimeType": mime_type, "data": base64.b64encode(result).decode()}

    def answer_permission(self, id: str, request_id: str, option_id: str) -> None:
        owner, options, future = self._permissions.get(request_id, (None, [], None))
        if owner != id or future is None or future.done():
            raise RpcError(rpc.NOT_FOUND, "This request has already been answered or has ended.")
        if option_id not in [option.get("optionId") for option in options]:
            raise RpcError(rpc.INVALID_PARAMS, f"Not one of the options: {option_id}")
        future.set_result({"outcome": "selected", "optionId": option_id})

    async def delete(self, id: str) -> None:
        """Forgets a session. The agent keeps its own copy, which it has no way to delete, but it is never shown again."""
        await self.cancel(id)
        self.store.delete_session(id)
        was_loaded = self._is_loaded(id)
        self._loaded.pop(id, None)
        if was_loaded:
            try:
                await self.agent.request("session/close", {"sessionId": id}, timeout=10)
            except (RpcError, TimeoutError) as exc:
                log.warning("could not close session: %s", exc or "timeout")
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
        for id in before ^ self._terminals:
            if self.store.session(id):
                self._changed(id)
                if id not in self._terminals and id in self._new_events:  # somebody is looking at it
                    self._keep(asyncio.create_task(self.open(id)))

    def _require(self, id: str):
        if session := self.store.session(id):
            return session
        raise RpcError(rpc.NOT_FOUND, f"No such session: {id}")

    def _is_loaded(self, id: str) -> bool:
        return self.agent.ready and id in self._loaded and self._loaded[id][0] == self.agent.generation

    def _is_outdated(self, session) -> bool:
        """Whether the conversation has gone on without us."""
        if not session["imported"]:
            return True
        mark = self._mark(session["id"])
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

    def _keep_mark(self, id: str) -> None:
        """After a turn of ours: what the agent has now is what we have. Unless a terminal may have had a hand in it."""
        if id in self._look_for_terminals():
            return
        mark = self._mark(id)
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
                mark = self._mark(id)
                if session["open_turns"] or mark is None or mark == self._loaded[id][1]:
                    return
                if any(each["open_turns"] for each in self.store.sessions()):
                    raise RpcError(
                        rpc.IN_USE,
                        "This conversation has gone on in a terminal. To catch up, the agent has to restart, but it is working on another one.",
                    )
                log.info("restarting the agent, since session %s has gone on in a terminal", id)
                await self.agent.restart()
            if self._is_outdated(session):
                await self._import(id)
            if not self._is_loaded(id):
                mark = self._mark(id)
                answer = await self.agent.request("session/resume", self._params(session), timeout=120)
                await self._has_opened(id, mark, answer)

    async def _import(self, id: str) -> None:
        """Gets the session's history from the agent, in place of what we have."""
        session = self._require(id)
        self._require_allowed(session["cwd"])
        mark = self._mark(id)
        ours = False
        self._importing[id] = []
        try:
            # An agent process that has had it once does not look again, and one that has it now would be outdated soon.
            if self._is_loaded(id) or id in self._look_for_terminals():
                answer = await self._ask_new_agent("session/load", self._params(session))
            else:
                answer = await self.agent.request("session/load", self._params(session), timeout=300)  # replays every update
                ours = True
            known = [json.loads(event["data"]) for event in self.store.events(id, 0, -1)]
            self.store.replace_events(id, pictures.carry_over(known, self._importing[id]))
        except TimeoutError:
            raise AgentUnavailable("The agent took too long to load the conversation.") from None
        finally:
            del self._importing[id]
        self.store.update_session(id, imported=1, mark=mark)
        if ours:
            await self._has_opened(id, mark, answer)
        elif not json.loads(self._require(id)["settings"]).keys() - {ACCEPT_ALL}:  # or it would seem to have another agent's
            self._keep_config(id, answer)
        self._wake(id)
        self._changed(id)  # what was told meanwhile lacked things

    async def _ask_new_agent(self, method: str, params: dict) -> dict:
        agent = self._new_agent()
        running = asyncio.create_task(agent.run())
        try:
            return await agent.request(method, params, timeout=300)
        finally:
            running.cancel()
            await asyncio.gather(running, return_exceptions=True)

    def _params(self, session) -> dict:
        return {"sessionId": session["id"], "cwd": session["cwd"], "mcpServers": []}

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
        match update.get("sessionUpdate"):
            case "session_info_update":
                if update.get("title"):
                    self.store.update_session(id, title=update["title"])
                    self._changed(id)
            case "config_option_update":
                self._keep_config(id, update)
                self._changed(id)
            case "available_commands_update" | "current_mode_update":
                pass  # the first is long, and no client shows it yet; the second is among the options too
            case _ if id in self._importing:
                self._importing[id].append(self._slim(id, update))
            case _ if session["imported"]:
                self._append(id, update)

    async def _on_request(self, method: str, params: dict) -> dict:
        if method != "session/request_permission":
            raise RpcError(rpc.METHOD_NOT_FOUND, f"Not supported: {method}")
        id, request_id = params["sessionId"], str(uuid.uuid4())
        session, options = self.store.session(id), params.get("options", [])
        if not session:
            return {"outcome": {"outcome": "cancelled"}}
        if self._accepts_all(session) and (outcome := _acceptance(options)):
            return {"outcome": outcome}  # the call itself is among the events
        future = asyncio.get_running_loop().create_future()
        self._permissions[request_id] = (id, options, future)
        self._append(
            id, {"sessionUpdate": "_yond/permission_requested", "requestId": request_id, "toolCall": params.get("toolCall"), "options": options}
        )
        self._changed(id)
        outcome = {"outcome": "cancelled"}
        try:
            outcome = await future  # for as long as it takes; cancelled if the agent dies
        finally:
            del self._permissions[request_id]
            if self.store.session(id):
                self._append(id, {"sessionUpdate": "_yond/permission_resolved", "requestId": request_id, "outcome": outcome})
                self._changed(id)
        return {"outcome": outcome}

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
