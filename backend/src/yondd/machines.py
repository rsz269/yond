"""
Cloud machines for the agents, which get them as MCP tools.

The agents never have the user's Google login: we run `gcloud`, and only ever with what the configuration lists. The
user is asked about each machine, by us and not by the agent, so that no setting of the agent's can skip it. There is one
machine at a time. What makes sure that it goes away again:

- Google is told to delete it after the agreed time, and does so even if this computer is off;
- we delete it a little earlier, and keep trying;
- now and then we look for machines with our label that we do not know of, and delete those.

What we are at is in the store, so that another yondd can go on with it.
"""

import asyncio
import json
import logging
import os
import re
import shutil
import subprocess
import time
import uuid
from collections.abc import Awaitable, Callable
from contextlib import contextmanager
from dataclasses import dataclass, field, replace
from datetime import datetime
from pathlib import Path

from .rpc import INVALID_PARAMS, METHOD_NOT_FOUND, RpcError
from .sandbox import ConfigError
from .store import Store

log = logging.getLogger("yondd.machines")

LABEL = "yond-machine"  # on all that we create; we never touch any others
USER = "agent"
WAIT = 45.0  # seconds for which a tool call may take; agents give up on longer ones
CHECK = 300.0  # seconds between looks at what there is
READY_WITHIN = 300.0  # seconds
RETRY = 20.0
POLL = 3.0
SERVER = "yond-machines"  # what the agents know us as
PROTOCOLS = ("2025-06-18", "2025-03-26")
APPROVED_NOTE = "The user agreed to start the machine. Call machine_status until it is ready, then continue."
READY_NOTE = "The cloud machine is ready. Call machine_status for how to log in, then continue."
FAILED_NOTE = "The machine could not be started: "  # and why

INSTRUCTIONS = (
    "Cloud machines for work that this computer cannot do, such as benchmarks on a certain kind of processor. Use these tools, "
    "not gcloud, which is not available here. Machines cost the user money by the minute: delete yours as soon as you are done."
)
TOOLS = [
    {
        "name": "list_machine_types",
        "description": "Lists the kinds of cloud machines that can be started, and for how long.",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
        "annotations": {"readOnlyHint": True},
    },
    {
        "name": "start_machine",
        "description": (
            "Starts a cloud machine, once the user has agreed: they are asked about each one. Returns how to log in over SSH, as a user "
            "who may use sudo. There can be only one machine at a time. It is deleted for good, with everything on it, after the given "
            "time, which cannot be extended, so ask for enough, and copy results back before. If this returns before the machine is ready, call "
            "machine_status until it is. Call delete_machine as soon as you are done."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "type": {"type": "string", "description": "One of the names from list_machine_types."},
                "hours": {"type": "number", "description": "After how many hours it is deleted at the latest."},
                "reason": {"type": "string", "description": "What it is for, in a few words. The user sees this when they are asked."},
                "image": {
                    "type": "string",
                    "description": "Optional image preset name from list_machine_types, or a custom GCE image name in the project when allowed.",
                },
                "image_family": {
                    "type": "string",
                    "description": "Optional custom GCE image family in the project when allowed (cannot be combined with image).",
                },
            },
            "required": ["type", "reason"],
            "additionalProperties": False,
        },
    },
    {
        "name": "machine_status",
        "description": "Tells whether there is a cloud machine, until when, and how to log in. Waits a while if one is being started.",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
        "annotations": {"readOnlyHint": True},
    },
    {
        "name": "delete_machine",
        "description": "Deletes the cloud machine that you have started, with everything on it. Copy what you need first.",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
]


class MachineError(Exception):
    pass


@dataclass(frozen=True)
class Kind:
    machine: str
    zone: str
    about: str = ""
    image: str = "ubuntu-2404-lts-amd64"
    image_project: str = "ubuntu-os-cloud"
    disk: int = 50  # GB
    disk_type: str = "hyperdisk-balanced"


@dataclass(frozen=True)
class Image:
    image: str | None = None  # exact GCE image name (--image=...)
    image_family: str | None = None  # GCE image family (--image-family=...)
    image_project: str | None = None  # defaults to Config.project
    disk: int | None = None  # optional minimum boot disk size in GB
    about: str = ""


@dataclass(frozen=True)
class FolderOverride:
    allow_project_images: bool | None = None
    hours: float | None = None
    max_hours: float | None = None
    types: dict[str, Kind] = field(default_factory=dict)
    images: dict[str, Image] = field(default_factory=dict)


def _validate_kind(kind: Kind) -> None:
    for name, value in vars(kind).items():
        if name != "about" and not re.fullmatch(r"[a-z0-9][a-z0-9.-]*", str(value)):
            raise ValueError(f"{name} = {value!r}")


def _validate_images(images: dict[str, Image]) -> None:
    for alias, img in images.items():
        if not alias or any(ch.isspace() for ch in alias):
            raise ValueError(f"image alias = {alias!r}")
        if bool(img.image) == bool(img.image_family):
            raise ValueError(f"image {alias!r} must set exactly one of `image` or `image_family`")
        for field_name, pattern in (("image", r"[a-z0-9][a-z0-9.-]*"), ("image_family", r"[a-z0-9][a-z0-9.-]*"), ("image_project", r"[a-z0-9][a-z0-9.:-]*")):
            val = getattr(img, field_name)
            if val is not None and (not isinstance(val, str) or not re.fullmatch(pattern, val)):
                raise ValueError(f"{field_name} = {val!r}")
        if img.disk is not None and (isinstance(img.disk, bool) or not isinstance(img.disk, int) or img.disk <= 0):
            raise ValueError(f"disk = {img.disk!r}")


@dataclass(frozen=True)
class Config:
    project: str
    kinds: dict[str, Kind]
    ssh_agent: str  # the socket of one that holds the agents' keys, and that they can use
    hours: float = 3
    max_hours: float = 8
    images: dict[str, Image] = field(default_factory=dict)
    allow_project_images: bool = False
    folders: dict[str, FolderOverride] = field(default_factory=dict)
    root: Path | None = None  # sandbox root, for resolving relative folder overrides

    @classmethod
    def parse(cls, given: dict, *, root: Path | None = None) -> Config:
        """From the configuration's [machines]."""
        try:
            given = dict(given)
            kinds = {name: Kind(**kind) for name, kind in given.pop("types").items()}
            images = {name: Image(**img) for name, img in given.pop("images", {}).items()}
            raw_folders = given.pop("folders", {})
            if not isinstance(raw_folders, dict):
                raise ValueError("`folders` has to be a table")
            folders: dict[str, FolderOverride] = {}
            for folder_name, raw in raw_folders.items():
                if not isinstance(folder_name, str) or not folder_name.strip() or not isinstance(raw, dict):
                    raise ValueError(f"folder override {folder_name!r} has to be a table")
                entry = dict(raw)
                f_types = {name: Kind(**kind) for name, kind in entry.pop("types", {}).items()}
                f_images = {name: Image(**img) for name, img in entry.pop("images", {}).items()}
                override = FolderOverride(types=f_types, images=f_images, **entry)
                if override.allow_project_images is not None and not isinstance(override.allow_project_images, bool):
                    raise ValueError(f"folders.{folder_name}.allow_project_images has to be true or false")
                for kind in f_types.values():
                    _validate_kind(kind)
                _validate_images(f_images)
                folders[folder_name] = override
            config = cls(kinds=kinds, images=images, folders=folders, root=root, **given)
            if not isinstance(config.allow_project_images, bool):
                raise ValueError("`allow_project_images` has to be true or false")
            for kind in kinds.values():  # all of these end up in gcloud's command line
                _validate_kind(kind)
            _validate_images(images)
            if not kinds or not re.fullmatch(r"[a-z0-9][a-z0-9.:-]*", config.project) or not 0 < config.hours <= config.max_hours <= 24:
                raise ValueError("`project`, `types`, `hours` and `max_hours` (up to 24) have to make sense")
            for folder_name, override in folders.items():
                h = config.hours if override.hours is None else override.hours
                mh = config.max_hours if override.max_hours is None else override.max_hours
                if isinstance(h, bool) or isinstance(mh, bool) or not 0 < h <= mh <= 24:
                    raise ValueError(f"folders.{folder_name}: `hours` and `max_hours` (up to 24) have to make sense")
            if not Path(config.ssh_agent).is_absolute():
                raise ValueError("`ssh_agent` has to be the full path of a socket")
        except (TypeError, ValueError, KeyError, AttributeError) as exc:
            raise ConfigError(f"[machines] in the configuration is wrong: {exc}; see backend/README.md") from None
        return config

    def for_cwd(self, cwd: str | None) -> Config:
        """Applies any matching [machines.folders.<name>] overrides, from shallowest to deepest."""
        if not cwd or not self.folders:
            return self
        target = Path(os.path.normpath(cwd)).resolve()
        matched: list[tuple[int, FolderOverride]] = []
        for name, override in self.folders.items():
            expanded = Path(name).expanduser()
            if expanded.is_absolute():
                base = Path(os.path.normpath(expanded)).resolve()
                if target.is_relative_to(base):
                    matched.append((len(base.parts), override))
            elif self.root is not None:
                base = Path(os.path.normpath(self.root / name)).resolve()
                if target.is_relative_to(base):
                    matched.append((len(base.parts), override))
            else:
                rel = Path(os.path.normpath(name)).parts
                if len(rel) <= len(target.parts) and target.parts[-len(rel) :] == rel:
                    matched.append((len(rel), override))
        if not matched:
            return self
        matched.sort(key=lambda item: item[0])
        cfg = self
        for _, ov in matched:
            cfg = replace(
                cfg,
                allow_project_images=cfg.allow_project_images if ov.allow_project_images is None else ov.allow_project_images,
                hours=cfg.hours if ov.hours is None else ov.hours,
                max_hours=cfg.max_hours if ov.max_hours is None else ov.max_hours,
                kinds=cfg.kinds | ov.types if ov.types else cfg.kinds,
                images=cfg.images | ov.images if ov.images else cfg.images,
            )
        return cfg


def is_ours(call: dict) -> bool:
    """Whether an agent asks for permission to use one of these tools. Each has its own way to say so."""
    if call.get("name") == "call_mcp_tool":  # agy; adds a hash suffix when another session has a different token
        server = (call.get("rawInput") or {}).get("ServerName")
        return isinstance(server, str) and bool(re.fullmatch(rf"{re.escape(SERVER)}(?:_[0-9a-f]+)?", server))
    name = ((call.get("_meta") or {}).get("claudeCode") or {}).get("toolName")
    return isinstance(name, str) and name.startswith(f"mcp__{SERVER}__")


def _program(name: str) -> str:
    if found := shutil.which(name) or shutil.which(name, path="/snap/bin"):
        return found
    raise MachineError(f"There is no {name} on the computer.")


def _gcloud_command(config: Config, *args: str, resource: str = "instances") -> list[str]:
    return [_program("gcloud"), "compute", resource, *args, f"--project={config.project}", "--quiet", "--format=json"]


def _ours(config: Config) -> list[str]:
    return _gcloud_command(config, "list", f"--filter=labels.{LABEL}:*")


def _span(seconds: float) -> str:
    minutes = max(0, round(seconds / 60))
    return f"{minutes // 60} h {minutes % 60} min" if minutes >= 60 else f"{minutes} min"


def note_from_user_message(update: dict, id: str) -> dict | None:
    """Turns what we have told the agent in the user's place into a tool call, so that it does not look like theirs. `id` is for one without any."""
    if update.get("sessionUpdate") != "user_message_chunk":
        return None
    text = (update.get("content") or {}).get("text")
    if not isinstance(text, str):
        return None
    if text == APPROVED_NOTE:
        title, status = "Cloud machine approved", "completed"
    elif text == READY_NOTE:
        title, status = "Cloud machine ready", "completed"
    elif text.startswith(FAILED_NOTE):
        title, status = "Cloud machine failed to start", "failed"
    else:
        return None
    return {
        "sessionUpdate": "tool_call",
        "toolCallId": update.get("messageId") or id,
        "title": title,
        "kind": "other",
        "status": status,
        "content": [{"type": "content", "content": {"type": "text", "text": text}}],
    }


def _hours(hours: float) -> str:
    return f"{hours:g} hour" + ("" if hours == 1 else "s")


class Machines:
    """
    `ask` puts a question to the user in a conversation: with its id, a title and the request's id. If that has
    been asked already, it goes on waiting for the answer. It returns whether they agree. `wake` prompts an idle conversation once its machine is
    approved, ready or failed to start, returning whether a turn was started. `goes_on` is whether another yondd has
    handed over to us.
    """

    def __init__(
        self,
        config: Config,
        store: Store,
        data: Path,
        ask: Callable[[str, str, str], Awaitable[bool]],
        wake: Callable[[str, str], bool] = lambda session, text: False,
        *,
        goes_on: bool = False,
    ):
        self.config, self.store, self.data, self._ask, self._wake_session = config, store, data, ask, wake
        self._state: dict = json.loads(store.get_meta("machine") or "{}")
        if self._state.get("status") == "asking" and not goes_on:
            self._end("yondd was restarted before the user had answered. Ask again if you still need it.")
        self._changed = asyncio.Event()
        self._running = 0  # commands
        self._calls = 0
        self._waiting = 0  # calls from the owning conversation waiting on the machine
        self._leaving = False

    # What we are at

    @property
    def status(self) -> str:
        """asking, creating, ready, deleting or ended."""
        return self._state.get("status", "ended")

    def _set(self, **changes) -> None:
        self._state |= changes
        self.store.set_meta("machine", json.dumps(self._state))

    def _tell(self, **changes) -> None:
        self._set(**changes)
        self._wake()

    def _wake(self) -> None:
        self._changed.set()
        self._changed = asyncio.Event()

    def _end(self, why: str) -> None:
        self._set(status="ended", why=why)

    async def _until(self, done: Callable[[], bool], timeout: float | None = None) -> None:
        """Waits for it, but not if another yondd is about to take over."""
        try:
            async with asyncio.timeout(timeout):
                while not done() and not self._leaving:
                    await self._changed.wait()
        except TimeoutError:
            pass

    def may_leave(self) -> bool:
        """Whether another yondd can go on from here. Has whatever stands in the way end soon."""
        if not self._leaving:
            self._leaving = True
            self._wake()
        return not self._running and not self._calls

    async def run(self) -> None:
        watching = asyncio.create_task(self._watch())
        try:
            if self.status == "ready":
                await self._try(self._give_key)  # the SSH agent may have been restarted
            while True:
                await self._step()
        finally:
            watching.cancel()

    async def _step(self) -> None:
        try:
            match self.status:
                case "asking":
                    state = self._state
                    img = f", image: {state['image_label']}" if state.get("image_label") else ""
                    title = f"Start a cloud machine for up to {_hours(state['hours'])}: {state['kind']} ({state['machine']}{img}). {state['reason']}"
                    if await self._ask(state["session"], title, state["request"]):
                        self._tell(status="creating", until=time.time() + state["hours"] * 3600)
                        self._notify_if_idle(APPROVED_NOTE)
                    else:
                        self._end("The user did not agree to start the machine.")
                        self._wake()
                case "creating":
                    await self._create()
                    if self._state.get("forgotten"):
                        self._tell(status="deleting", why="")
                    else:
                        self._tell(status="ready", told=False)
                        log.info("machine %s is ready", self._state["name"])
                        self._notify_if_idle(READY_NOTE, mark="told")
                case "ready":
                    left = self._state["until"] - time.time()
                    await self._wait(lambda: self.status != "ready", left)
                    if self.status == "ready" and self._state["until"] <= time.time():
                        self._tell(status="deleting", why="Its time was up, so it has been deleted.")
                case "deleting":
                    await self._delete(self._state["name"], self._state["zone"])
                    await self._forget_key()
                    self._tell(status="ended")
                    if self._state.get("failed"):
                        self._notify_if_idle(self._state["why"], mark="told")
                case _:
                    await self._wait(lambda: self.status != "ended")
        except Exception as exc:  # whatever it is, a machine must not be left behind, nor the agents be ended
            log.warning("%s: %s", self.status, exc, exc_info=not isinstance(exc, MachineError))
            if self.status == "creating":  # there may be something, whatever they say
                self._tell(status="deleting", why=f"{FAILED_NOTE}{exc}", failed=True, told=False)
            else:
                await asyncio.sleep(RETRY)

    def _notify_if_idle(self, text: str, *, mark: str | None = None) -> None:
        """If the owning conversation is no longer waiting, wakes it with `text`."""
        if self._waiting or self._leaving or self._state.get("forgotten") or (mark and self._state.get(mark) is not False):
            return
        if self._wake_session(self._state["session"], text) and mark:
            self._set(**{mark: True})

    def turn_ended(self, session: str) -> None:
        """If the agent stopped waiting right as its machine became ready or failed, wakes it."""
        if self._state.get("session") != session:
            return
        if self.status == "ready":
            self._notify_if_idle(READY_NOTE, mark="told")
        elif self.status == "ended" and self._state.get("failed"):
            self._notify_if_idle(self._state["why"], mark="told")

    async def _wait(self, done: Callable[[], bool], timeout: float | None = None) -> None:
        """Like `_until`, but stays here while we are leaving: nothing may begin then."""
        try:
            async with asyncio.timeout(timeout):
                while not done():
                    await self._changed.wait()
        except TimeoutError:
            pass
        if self._leaving:
            await asyncio.Event().wait()

    async def _try(self, action: Callable[[], Awaitable[None]]) -> None:
        try:
            await action()
        except MachineError as exc:
            log.warning("%s", exc)

    async def _watch(self) -> None:
        """Finds machines that were forgotten, and notices if ours is gone."""
        sure = False
        while True:
            if self._leaving:
                return
            if not sure or self.status != "ended":
                name, was = self._state.get("name"), self.status
                try:
                    found = json.loads(await self._run(_ours(self.config)) or "[]")
                    for each in found:
                        if each["name"] != self._state.get("name") or self.status == "ended":
                            log.warning("deleting machine %s, which was forgotten", each["name"])
                            await self._delete(each["name"], each["zone"].rsplit("/", 1)[-1])
                    if was == self.status == "ready" and name == self._state["name"] and name not in [each["name"] for each in found]:
                        self._tell(status="deleting", why="The machine is gone: somebody else has deleted it.")
                    sure = True
                except Exception as exc:
                    log.warning("could not look for machines: %s", exc)
                    sure = False
            await asyncio.sleep(CHECK)

    # Doing it

    async def _run(self, command: list[str], timeout: float = 300, **environment: str) -> str:
        self._running += 1
        try:
            process = await asyncio.create_subprocess_exec(
                *command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=os.environ | environment
            )
            try:
                out, err = await asyncio.wait_for(process.communicate(), timeout)
            except TimeoutError:
                process.kill()
                await process.wait()
                raise MachineError(f"{Path(command[0]).name} took too long.") from None
            if process.returncode:
                raise MachineError(err.decode(errors="replace").strip()[-600:] or f"{Path(command[0]).name} failed.")
            return out.decode()
        except OSError as exc:
            raise MachineError(str(exc)) from None
        finally:
            self._running -= 1

    async def _gcloud(self, *args: str) -> str:
        return await self._run(_gcloud_command(self.config, *args))

    @property
    def _key(self) -> Path:
        return self.data / "machine-key"  # where the agents cannot read it

    @property
    def _ssh_config(self) -> Path:
        return self.data / "machine-ssh"

    async def _create(self) -> None:
        state = self._state
        name, zone = state["name"], f"--zone={state['zone']}"
        kind = self._config_for(state.get("session")).kinds.get(state["kind"])
        if not state.get("created"):
            if not kind and not state.get("disk_type"):
                raise MachineError("The configuration has changed.")
            await self._forget_key()
            await self._run([_program("ssh-keygen"), "-q", "-t", "ed25519", "-N", "", "-C", name, "-f", str(self._key)])
            metadata = self.data / "machine-login"
            metadata.write_text(f"{USER}:{self._key.with_suffix('.pub').read_text()}")
            image_arg = state.get("image_arg") or f"--image-family={kind.image}"
            image_project = state.get("image_project") or kind.image_project
            disk = state.get("disk") or kind.disk
            disk_type = state.get("disk_type") or kind.disk_type
            try:
                await self._gcloud(
                    "create", name, zone, f"--machine-type={state['machine']}", image_arg, f"--image-project={image_project}",
                    f"--boot-disk-size={disk}GB", f"--boot-disk-type={disk_type}", "--boot-disk-auto-delete",
                    f"--max-run-duration={round(state['hours'] * 3600)}s", "--instance-termination-action=DELETE",
                    "--no-service-account", "--no-scopes", f"--labels={LABEL}=1",
                    "--metadata=enable-guest-attributes=TRUE", f"--metadata-from-file=ssh-keys={metadata}",
                )  # fmt: skip
            finally:
                metadata.unlink(missing_ok=True)
            self._set(created=True)
        if self._state.get("forgotten"):
            return
        if not state.get("address"):
            about = json.loads(await self._gcloud("describe", name, zone))
            self._set(address=about["networkInterfaces"][0]["accessConfigs"][0]["natIP"])
        deadline = time.time() + READY_WITHIN
        while True:
            if self._leaving:
                await asyncio.Event().wait()
            if self._state.get("forgotten"):
                return
            try:
                if not state.get("host_key"):  # as Google tells it, so nobody can pretend to be the machine
                    found = json.loads(await self._gcloud("get-guest-attributes", name, zone, "--query-path=hostkeys/"))
                    self._set(host_key=next(f"ssh-ed25519 {each['value']}" for each in found if each["key"] == "ssh-ed25519"))
                await self._give_key()
                await self._run([_program("ssh"), "-F", str(self._ssh_config), "-o", "BatchMode=yes", "-o", "ConnectTimeout=5", "machine", "true"], 20)
                return
            except (MachineError, StopIteration) as exc:
                if time.time() > deadline:
                    raise MachineError(f"It did not let us in: {exc or 'no host key'}") from None
            await asyncio.sleep(POLL)

    async def _delete(self, name: str, zone: str) -> None:
        try:
            await self._gcloud("delete", name, f"--zone={zone}", "--delete-disks=all")
        except MachineError as exc:
            if "was not found" not in str(exc):
                raise
        log.info("machine %s is deleted", name)

    async def _give_key(self) -> None:
        """The agents can log in with it, but only there, and never see it."""
        state = self._state
        hosts = self.data / "machine-hosts"
        hosts.write_text(f"{state['address']} {state['host_key']}\n")
        self._ssh_config.write_text(self._login())
        command = [_program("ssh-add"), "-q", "-t", str(max(1, round(state["until"] - time.time()))), "-H", str(hosts)]
        await self._run([*command, "-h", f"{USER}@{state['address']}", str(self._key)], SSH_AUTH_SOCK=self.config.ssh_agent)

    async def _forget_key(self) -> None:
        if self._key.exists():
            try:
                await self._run([_program("ssh-add"), "-q", "-d", str(self._key)], SSH_AUTH_SOCK=self.config.ssh_agent)
            except MachineError as exc:
                log.debug("%s", exc)  # the agent has dropped it itself when its time was up
        for file in self.data.glob("machine-*"):
            file.unlink()

    def _login(self) -> str:
        state = self._state
        return (
            f"Host machine\n  HostName {state['address']}\n  User {USER}\n  IdentityAgent {self.config.ssh_agent}\n"
            f"  HostKeyAlgorithms ssh-ed25519\n  KnownHostsCommand /usr/bin/echo %H {state['host_key']}\n"
            "  UserKnownHostsFile /dev/null\n  StrictHostKeyChecking yes\n  ServerAliveInterval 30\n"
        )

    # What the agents get

    @contextmanager
    def calling(self):
        """While a call is being answered, no other yondd can take over."""
        self._calls += 1
        try:
            yield
        finally:
            self._calls -= 1

    async def answer(self, message: dict, session: str | None) -> dict | None:
        """To a message in MCP from the agent in this conversation. None if it does not want an answer."""
        method, params = message.get("method"), message.get("params") or {}
        if "id" not in message or not method:
            return None
        try:
            match method:
                case "initialize":
                    asked = params.get("protocolVersion")
                    result: dict = {
                        "protocolVersion": asked if asked in PROTOCOLS else PROTOCOLS[0],
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": SERVER, "version": "1"},
                        "instructions": INSTRUCTIONS,
                    }
                case "ping":
                    result = {}
                case "tools/list":
                    result = {"tools": TOOLS}
                case "tools/call":
                    if not session:
                        raise RpcError(INVALID_PARAMS, "The conversation has not begun yet.")
                    try:
                        text, failed = await self._call(params.get("name"), params.get("arguments") or {}, session), False
                    except MachineError as exc:
                        text, failed = str(exc), True
                    result = {"content": [{"type": "text", "text": text}], "isError": failed}
                case _:
                    raise RpcError(METHOD_NOT_FOUND, f"Not supported: {method}")
        except RpcError as exc:
            return {"jsonrpc": "2.0", "id": message["id"], "error": exc.to_json()}
        return {"jsonrpc": "2.0", "id": message["id"], "result": result}

    def _config_for(self, session: str | None) -> Config:
        found = self.store.session(session) if session else None
        return self.config.for_cwd(found["cwd"] if found else None)

    async def _call(self, tool: str | None, args: dict, session: str) -> str:
        cfg = self._config_for(session)
        match tool:
            case "list_machine_types":
                lines = [f"- {name}: {kind.machine} in {kind.zone}" + (f". {kind.about}" if kind.about else "") for name, kind in cfg.kinds.items()]
                lines.append(f"For {_hours(cfg.hours)} unless you say otherwise, and {_hours(cfg.max_hours)} at most.")
                if cfg.images:
                    lines.append("")
                    lines.append("Configured images (pass as `image`):")
                    for name, img in cfg.images.items():
                        target = img.image or f"family {img.image_family}"
                        proj = img.image_project or cfg.project
                        lines.append(f"- {name}: {target} in {proj}" + (f". {img.about}" if img.about else ""))
                if cfg.allow_project_images:
                    project_images = await self._list_project_images()
                    lines.append("")
                    if project_images:
                        lines.append(f"Custom images in {cfg.project} (pass `image` or `image_family`):")
                        for each in project_images:
                            fam = f" (family: {each['family']})" if each.get("family") else ""
                            desc = f". {each['description']}" if each.get("description") else ""
                            lines.append(f"- {each['name']}{fam}{desc}")
                    else:
                        lines.append(f"Custom images in {cfg.project} are allowed via `image` or `image_family`.")
                return "\n".join(lines)
            case "start_machine":
                self._start(args, session)
            case "machine_status":
                pass
            case "delete_machine":
                self._require_own(session)
                if self.status == "asking":
                    raise MachineError("The user has not answered yet, so there is nothing to delete.")
                if self.status in ("creating", "ready"):
                    if self.status == "creating":
                        raise MachineError("It is still being started. Call machine_status until it is ready, then delete it.")
                    self._tell(status="deleting", why="It has been deleted, as you asked.")
                await self._until(lambda: self.status == "ended", WAIT)
                return self._describe(session)
            case _:
                raise RpcError(INVALID_PARAMS, f"No such tool: {tool}")
        if self._state.get("session") == session:
            self._waiting += 1
            try:
                await self._until(lambda: self.status in ("ready", "ended"), WAIT)
            finally:
                self._waiting -= 1
        text = self._describe(session)
        if self._state.get("session") == session and self.status in ("ready", "ended") and self._state.get("told") is False:
            self._set(told=True)
        return text

    async def _list_project_images(self) -> list[dict]:
        try:
            raw = await self._run(_gcloud_command(self.config, "list", "--no-standard-images", resource="images"), timeout=15)
            return json.loads(raw or "[]")
        except (MachineError, ValueError) as exc:
            log.warning("could not list project images: %s", exc)
            return []

    def _resolve_image(self, cfg: Config, kind: Kind, args: dict) -> tuple[str, str, int, str | None]:
        """Returns `(image_arg, image_project, disk_gb, image_label)` for gcloud create."""
        image, family = args.get("image"), args.get("image_family")
        if image is not None and family is not None:
            raise MachineError("Give either `image` or `image_family`, not both.")
        if image is None and family is None:
            return f"--image-family={kind.image}", kind.image_project, kind.disk, None
        if image is not None:
            if not isinstance(image, str) or not image.strip():
                raise MachineError("`image` has to be a non-empty string.")
            if preset := cfg.images.get(image):
                arg = f"--image={preset.image}" if preset.image else f"--image-family={preset.image_family}"
                project = preset.image_project or cfg.project
                disk = max(kind.disk, preset.disk) if preset.disk else kind.disk
                return arg, project, disk, image
            if cfg.allow_project_images:
                if not re.fullmatch(r"[a-z0-9][a-z0-9.-]*", image):
                    raise MachineError(f"Invalid image name: {image!r}")
                return f"--image={image}", cfg.project, kind.disk, image
            if cfg.images:
                raise MachineError(f"There is no such image. Choose one of: {', '.join(cfg.images)}")
            raise MachineError("Custom images are not enabled in yondd's configuration.")
        if not cfg.allow_project_images:
            raise MachineError("Custom project image families are not enabled in yondd's configuration.")
        if not isinstance(family, str) or not re.fullmatch(r"[a-z0-9][a-z0-9.-]*", family):
            raise MachineError(f"Invalid image family: {family!r}")
        return f"--image-family={family}", cfg.project, kind.disk, f"family:{family}"

    def _start(self, args: dict, session: str) -> None:
        cfg = self._config_for(session)
        kind, hours, reason = cfg.kinds.get(str(args.get("type"))), args.get("hours", cfg.hours), args.get("reason")
        if not kind:
            raise MachineError(f"There is no such type. Choose one of: {', '.join(cfg.kinds)}")
        if isinstance(hours, bool) or not isinstance(hours, int | float) or not 0.25 <= hours <= cfg.max_hours:
            raise MachineError(f"`hours` has to be a number from 0.25 to {cfg.max_hours:g}.")
        if not isinstance(reason, str) or not reason.strip():
            raise MachineError("Say in `reason` what it is for. The user decides by that.")
        image_arg, image_project, disk, image_label = self._resolve_image(cfg, kind, args)
        if self.status != "ended":
            raise MachineError("There can be only one machine at a time. " + self._describe(session))
        if self._leaving:
            raise MachineError("yondd is being updated. Try again in a few seconds.")
        id = uuid.uuid4()
        self._state = {
            "session": session,
            "kind": str(args["type"]),
            "machine": kind.machine,
            "zone": kind.zone,
            "hours": hours,
            "image_arg": image_arg,
            "image_project": image_project,
            "disk": disk,
            "disk_type": kind.disk_type,
            **({"image_label": image_label} if image_label else {}),
        }
        self._tell(status="asking", reason=" ".join(reason.split())[:200], name=f"yond-{id.hex[:10]}", request=str(id))

    def _require_own(self, session: str) -> None:
        if self.status == "ended":
            raise MachineError("There is no machine.")
        if self._state["session"] != session:
            raise MachineError("The machine belongs to another conversation, which alone can delete it.")

    def _describe(self, session: str) -> str:
        state, own = self._state, self._state.get("session") == session
        if self.status == "ended":
            return "There is no machine." + (f" About your last one: {state['why']}" if own and state.get("why") else "")
        if not own:
            until = f", until {_span(state['until'] - time.time())} from now at the latest" if state.get("until") else ""
            return f"Another conversation has a machine or has asked for one{until}. You can start one when it is gone."
        match self.status:
            case "asking":
                return "The user has not answered yet whether you may start it. Call machine_status to go on waiting."
            case "creating":
                return "The machine is being started. Call machine_status to go on waiting."
            case "deleting":
                return "The machine is being deleted."
        return (
            f"The machine is ready: {state['kind']} ({state['machine']}). It is deleted in {_span(state['until'] - time.time())}, with everything on "
            "it. Save how to log in:\n\n"
            f"mkdir -p ~/.ssh && cat > ~/.ssh/machine <<'EOF'\n{self._login()}EOF\n\n"
            "Then use `ssh -F ~/.ssh/machine machine COMMAND`, `scp -F ~/.ssh/machine FILE machine:` and `rsync -e 'ssh -F ~/.ssh/machine'`. "
            "You may use sudo there. Call delete_machine as soon as you are done."
        )

    def forget(self, session: str) -> None:
        """The conversation is gone, so nobody will use its machine."""
        if self._state.get("session") != session:
            return
        if self.status == "ready":
            self._tell(status="deleting", why="")
        elif self.status == "creating":
            self._tell(forgotten=True)


def show(config: Config, delete: bool) -> None:
    """For the user, in a terminal."""
    try:
        found = json.loads(subprocess.run(_ours(config), capture_output=True, text=True, check=True).stdout or "[]")
        if not found:
            print("There are no machines.")
        for each in found:
            zone = each["zone"].rsplit("/", 1)[-1]
            created = datetime.fromisoformat(each["creationTimestamp"]).astimezone().strftime("%Y-%m-%d %H:%M %Z")
            print(f"{each['name']}  {each['machineType'].rsplit('/', 1)[-1]}  {zone}  {each['status'].lower()}, created {created}")
            if delete:
                subprocess.run(_gcloud_command(config, "delete", each["name"], f"--zone={zone}", "--delete-disks=all"), check=True, capture_output=True, text=True)
                print("  deleted")
    except subprocess.CalledProcessError as exc:
        raise SystemExit(exc.stderr.strip()) from None
    except MachineError as exc:
        raise SystemExit(str(exc)) from None
