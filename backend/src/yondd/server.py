"""The WebSocket servers that clients connect to. See README.md for the protocol."""

import asyncio
import json
import logging
import os
import socket
import ssl
import struct
from http import HTTPStatus
from pathlib import Path

from websockets.asyncio.server import Server, ServerConnection, serve, unix_serve
from websockets.exceptions import ConnectionClosed
from websockets.http11 import Request, Response

from . import rpc
from .hub import Hub, spawn
from .rpc import RpcError
from .store import Store

log = logging.getLogger("yondd.server")

MAX_MESSAGE = 42 * 1024 * 1024  # the agent takes 30 MiB of images, which is 40 MiB in base64
BATCH = 200


class Client:
    """One authenticated connection. Local ones have no device."""

    def __init__(self, hub: Hub, connection: ServerConnection, device_id: str | None = None):
        self.hub, self.connection, self.device_id = hub, connection, device_id
        self.tasks: set[asyncio.Task] = set()
        self.subscriptions: dict[str, asyncio.Task] = {}
        self.dirty: set[str | None] = set()  # sessions to report as changed; None is the agent
        self.wake = asyncio.Event()

    async def run(self) -> None:
        self.hub.listeners.add(self._on_change)
        spawn(self.tasks, self._report_changes())
        if self.device_id:
            spawn(self.tasks, self._watch_revocation(self.device_id))
        try:
            async for text in self.connection:
                try:
                    message = json.loads(text)
                    if not isinstance(message, dict) or not isinstance(message.get("method"), str):
                        raise ValueError
                except ValueError:
                    await self.send(rpc.error(None, RpcError(rpc.INVALID_REQUEST, "Not a JSON-RPC request.")))
                    continue
                spawn(self.tasks, self._handle(message))
        finally:
            self.hub.listeners.discard(self._on_change)
            for task in list(self.tasks):
                task.cancel()

    async def send(self, message: dict) -> None:
        await self._send_text(rpc.dumps(message))

    async def _send_text(self, text: str) -> None:
        try:
            await self.connection.send(text)
        except ConnectionClosed:
            pass

    async def _handle(self, message: dict) -> None:
        id = message.get("id")
        try:
            answer = rpc.result(id, await self._call(message["method"], message.get("params") or {}))
        except RpcError as exc:
            answer = rpc.error(id, exc)
        except (KeyError, TypeError, ValueError, AttributeError) as exc:
            log.warning("bad %s request: %r", message["method"], exc)
            answer = rpc.error(id, RpcError(rpc.INVALID_PARAMS, "Missing or malformed parameters."))
        except TimeoutError:
            answer = rpc.error(id, RpcError(rpc.AGENT_UNAVAILABLE, "The agent did not answer in time."))
        except Exception:
            log.exception("%s failed", message["method"])
            answer = rpc.error(id, RpcError(rpc.INTERNAL_ERROR, "Internal error."))
        if id is not None:
            await self.send(answer)

    async def _call(self, method: str, params: dict):
        hub = self.hub
        match method:
            case "initialize":
                return {
                    "protocolVersion": 1,
                    "agentInfo": {"name": "yondd", "version": "0.1.0"},
                    "agentCapabilities": hub.agent.info.get("agentCapabilities", {}),
                    "_meta": {
                        **describe(hub.store),
                        "agent": self._agent_state(),
                        "agents": [{"id": id, "name": hub.name(id) or id} for id in hub.profiles],
                    },
                }
            case "session/list":
                return {"sessions": await hub.list_sessions()}
            case "_yond/folders":
                box = hub.sandbox
                return {"folders": [{"cwd": cwd, "folder": box.name(cwd)} for cwd in box.folders()] if box else []}
            case "session/new":
                return await hub.new_session(params["cwd"], params.get("agent"))
            case "session/prompt":
                return await hub.prompt(params["sessionId"], params["prompt"], params.get("messageId"))
            case "session/cancel":
                await hub.cancel(params["sessionId"])
                return {}
            case "_yond/session/subscribe":
                return await self._subscribe(params["sessionId"], int(params.get("after", 0)), params.get("atOnce") is True)
            case "_yond/session/refresh":
                await hub.open(params["sessionId"])
                return {}
            case "_yond/session/unsubscribe":
                if task := self.subscriptions.pop(params["sessionId"], None):
                    task.cancel()
                return {}
            case "_yond/usage":
                return {"limits": await hub.usage(params["sessionId"])}
            case "_yond/picture":
                path, blob = params.get("path"), params.get("blob")
                if not path and not blob:
                    raise KeyError("path")
                return await hub.picture(params["sessionId"], path=path, blob=blob, height=params.get("height"))
            case "_yond/session/rename":
                title = params["title"]
                if not isinstance(title, str):
                    raise TypeError("title")
                return hub.rename(params["sessionId"], title)
            case "_yond/session/delete":
                await hub.delete(params["sessionId"])
                return {}
            case "_yond/permission/answer":
                hub.answer_permission(params["sessionId"], params["requestId"], params["optionId"])
                return {}
            case "_yond/session/options":
                return await hub.options(params["sessionId"])
            case "session/set_config_option":
                return await hub.set_option(params["sessionId"], params["configId"], params["value"])
        raise RpcError(rpc.METHOD_NOT_FOUND, f"No such method: {method}")

    async def _subscribe(self, id: str, after: int, at_once: bool) -> dict:
        opened = (self.hub.open_soon(id) if at_once else None) or await self.hub.open(id)
        if old := self.subscriptions.pop(id, None):
            old.cancel()
        # A client ahead of us has history from before the daemon lost its data, and must start over.
        reset = after > self.hub.store.last_seq(id)
        self.subscriptions[id] = spawn(self.tasks, self._stream(id, 0 if reset else after))
        return {**opened, "reset": reset}

    async def _stream(self, id: str, after: int) -> None:
        """Sends the events after `after`, old and new alike. A slow client only slows down its own stream."""
        await asyncio.sleep(0)  # lets the subscribe answer go first
        while self.hub.store.session(id):
            for event in self.hub.store.events(id, after, BATCH):
                after = event["seq"]
                # Put together as text, since long sessions have many of them and `data` is JSON already.
                params = f'{{"sessionId":{json.dumps(id)},"update":{event["data"]},"_meta":{{"seq":{after},"ts":{event["ts"]}}}}}'
                await self._send_text(f'{{"jsonrpc":"2.0","method":"session/update","params":{params}}}')
            await self.hub.wait_for_events(id, after)

    def _agent_state(self) -> dict:
        return {"ready": self.hub.agent.ready, **self.hub.agent.info.get("agentInfo", {})}

    def _on_change(self, id: str | None) -> None:
        self.dirty.add(id)
        self.wake.set()

    async def _report_changes(self) -> None:
        while True:
            await self.wake.wait()
            self.wake.clear()
            dirty, self.dirty = self.dirty, set()
            for id in dirty:
                if id is None:
                    await self.send(rpc.notification("_yond/agent", self._agent_state()))
                elif summary := self.hub.summary(id):
                    await self.send(rpc.notification("_yond/session/changed", {"session": summary}))
                else:
                    await self.send(rpc.notification("_yond/session/deleted", {"sessionId": id}))

    async def _watch_revocation(self, device_id: str) -> None:
        while self.hub.store.device_exists(device_id):
            await asyncio.sleep(REVOCATION_CHECK)
        await self.connection.close(4401, "revoked")


REVOCATION_CHECK = 5.0  # seconds; `yondd revoke` runs in another process
PAIRING_TIMEOUT = 15.0


# For both servers. Browsers always send an Origin, so this keeps web pages out.
OPTIONS = {"max_size": MAX_MESSAGE, "origins": [None], "server_header": None}


def describe(store: Store) -> dict:
    return {"serverId": store.get_meta("server_id"), "serverName": socket.gethostname()}


async def start_server(hub: Hub, host: str, port: int, tls: ssl.SSLContext | None) -> Server:
    store = hub.store

    def token_of(request: Request) -> str | None:
        header = request.headers.get("Authorization")
        return None if header is None else header.removeprefix("Bearer ")

    def check(connection: ServerConnection, request: Request) -> Response | None:
        token = token_of(request)
        if token is not None and not store.device(token):
            return connection.respond(HTTPStatus.UNAUTHORIZED, "This device is not paired.\n")
        return None

    async def handle(connection: ServerConnection) -> None:
        try:
            assert connection.request
            token = token_of(connection.request) or await pair(connection)
            device = token and store.device(token)
            if not device:
                return
            store.device_seen(device["id"])
            await Client(hub, connection, device["id"]).run()
        except ConnectionClosed:
            pass

    async def pair(connection: ServerConnection) -> str | None:
        """Without a token, a client can do one thing, once: trade a pairing code for a token."""
        id = None
        try:
            message = json.loads(await asyncio.wait_for(connection.recv(), PAIRING_TIMEOUT))
            id = message.get("id")
            if message["method"] != "_yond/pair":
                raise RpcError(rpc.UNAUTHORIZED, "Pair first.")
            params = message["params"]
            token = store.pair(str(params["code"]), str(params["name"])[:100])
            if token is None:
                raise RpcError(rpc.UNAUTHORIZED, "The pairing code is wrong, used or expired.")
            await connection.send(rpc.dumps(rpc.result(id, {"token": token, **describe(store)})))
            return token
        except TimeoutError, ValueError, KeyError, TypeError, AttributeError:
            failure = RpcError(rpc.INVALID_REQUEST, "Pair first.")
        except RpcError as exc:
            failure = exc
        await connection.send(rpc.dumps(rpc.error(id, failure)))
        await connection.close(4401, "unauthorized")
        return None

    return await serve(handle, host, port, ssl=tls, process_request=check, **OPTIONS)


async def start_local_server(hub: Hub, path: Path) -> Server:
    """
    For programs of the same user on this computer, without pairing or TLS: they could run the agent themselves.
    Only that user can open the socket file, and the kernel tells us who did.
    """

    def check(connection: ServerConnection, request: Request) -> Response | None:
        if peer_uid(connection.transport.get_extra_info("socket")) not in (os.getuid(), None):
            return connection.respond(HTTPStatus.FORBIDDEN, "This socket belongs to another user.\n")
        return None

    async def handle(connection: ServerConnection) -> None:
        try:
            await Client(hub, connection).run()
        except ConnectionClosed:
            pass

    umask = os.umask(0o177)
    try:
        return await unix_serve(handle, str(path), process_request=check, **OPTIONS)
    finally:
        os.umask(umask)


def peer_uid(connected: socket.socket) -> int | None:
    """The user at the other end, or None where the system cannot tell (it is a Linux feature)."""
    if not hasattr(socket, "SO_PEERCRED"):
        return None
    _pid, uid, _gid = struct.unpack("3i", connected.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i")))
    return uid
