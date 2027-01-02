"""
Minimalistic localhost-only HTTP REST + SSE server and static web client for yondd.

Uses only Python's standard library (`asyncio`) so yondd gains no extra dependencies.
Only this computer can connect, but that includes the agents, which share its network. So everything but the page itself
needs the token of a paired device, which the page gets for a code from `yondd web`. It keeps the token in localStorage
and sends it as a header. A cookie would not do: browsers send those to all ports of a host, so also to a server that an
agent runs. For the same reason the page is only at 127.0.0.1, not at localhost, where ::1 could be somebody else.
"""

import asyncio
import json
import logging
import mimetypes
import socket
from http import HTTPStatus
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlsplit

from . import rpc
from .hub import Hub, spawn
from .rpc import RpcError
from .server import BATCH, MAX_MESSAGE, REVOCATION_CHECK, describe

log = logging.getLogger("yondd.web")

STATIC_DIR = Path(__file__).parent / "web"
MAX_HEADER_BYTES = 64 * 1024
PING_INTERVAL = 20.0
READ_TIMEOUT = 30.0
MAX_SIGN_IN = 1024  # bytes
MCP = "/mcp"  # for the agents, not for browsers: they get a token for each conversation

MIME_TYPES = {
    ".html": "text/html; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".mjs": "text/javascript; charset=utf-8",
    ".svg": "image/svg+xml",
    ".json": "application/json; charset=utf-8",
    ".png": "image/png",
    ".ico": "image/x-icon",
    ".woff2": "font/woff2",
    ".ttf": "font/ttf",
}

CSP = (
    "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
    "img-src 'self' data: blob:; connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
)


class _HttpError(Exception):
    def __init__(self, status: HTTPStatus, message: str, code: int | None = None):
        super().__init__(message)
        self.status, self.message, self.code = status, message, code


def _rpc_status(code: int) -> HTTPStatus:
    match code:
        case rpc.NOT_FOUND:
            return HTTPStatus.NOT_FOUND
        case rpc.INVALID_PARAMS | rpc.INVALID_REQUEST:
            return HTTPStatus.BAD_REQUEST
        case rpc.UNAUTHORIZED:
            return HTTPStatus.UNAUTHORIZED
        case rpc.IN_USE:
            return HTTPStatus.CONFLICT
        case rpc.AGENT_UNAVAILABLE:
            return HTTPStatus.SERVICE_UNAVAILABLE
        case _:
            return HTTPStatus.INTERNAL_SERVER_ERROR


def _json_bytes(payload) -> bytes:
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def _sse_frame(event: str, payload, *, id: int | None = None) -> bytes:
    lines = []
    if id is not None:
        lines.append(f"id: {id}")
    lines.append(f"event: {event}")
    lines.append(f"data: {json.dumps(payload, ensure_ascii=False, separators=(',', ':'))}")
    return ("\n".join(lines) + "\n\n").encode("utf-8")


class WebServer:
    """Handles HTTP REST requests, SSE streams, and static assets for one Hub."""

    def __init__(self, hub: Hub, static_dir: Path | None = None):
        self.hub = hub
        self.static_dir = (static_dir or STATIC_DIR).resolve()
        self._tasks: set[asyncio.Task] = set()

    async def handle_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        task = asyncio.current_task()
        if task:
            self._tasks.add(task)
            task.add_done_callback(self._tasks.discard)
        try:
            while True:
                request = await self._read_request(reader, writer)
                if request is None:
                    return
                method, target, headers, body = request
                keep_alive = headers.get("connection", "").lower() != "close"
                streamed = await self._dispatch(method, target, headers, body, writer, keep_alive)
                if streamed or not keep_alive:
                    return
        except _HttpError as exc:
            await self._send_json(writer, exc.status, {"error": {"code": exc.code, "message": exc.message}}, keep_alive=False)
        except (ConnectionError, BrokenPipeError, TimeoutError, asyncio.CancelledError):
            pass
        except Exception:
            log.exception("unhandled web error")
            try:
                await self._send_json(
                    writer, HTTPStatus.INTERNAL_SERVER_ERROR, {"error": {"code": rpc.INTERNAL_ERROR, "message": "Internal error."}}, keep_alive=False
                )
            except OSError:
                pass
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except OSError:
                pass

    async def close(self) -> None:
        for task in list(self._tasks):
            task.cancel()
        if self._tasks:
            await asyncio.gather(*self._tasks, return_exceptions=True)

    def _check(self, path: str, headers: dict[str, str], host: str) -> None:
        """Before anything else is read. Fails unless the request may go on."""
        if headers.get("host") != host:
            raise _HttpError(HTTPStatus.FORBIDDEN, f"Use http://{host}/")
        if not path.startswith("/api/") and path != MCP:
            return
        if headers.get("origin", f"http://{host}") != f"http://{host}":
            raise _HttpError(HTTPStatus.FORBIDDEN, "Cross-origin requests are not allowed.")
        if path == MCP:
            if not self.hub.machines or self._token(headers) not in self.hub.tokens:
                raise _HttpError(HTTPStatus.UNAUTHORIZED, "Not for you.", rpc.UNAUTHORIZED)
            return
        if path != "/api/sign-in" and not self._device(headers):
            raise _HttpError(HTTPStatus.UNAUTHORIZED, "Not signed in.", rpc.UNAUTHORIZED)

    def _device(self, headers: dict[str, str]):
        token = self._token(headers)
        return self.hub.store.device(token) if token else None

    @staticmethod
    def _token(headers: dict[str, str]) -> str | None:
        scheme, _, token = headers.get("authorization", "").partition(" ")
        return token if scheme == "Bearer" and token else None

    async def _read_request(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> tuple[str, str, dict[str, str], bytes] | None:
        try:
            raw_head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), READ_TIMEOUT)
        except (asyncio.IncompleteReadError, TimeoutError):
            return None
        except asyncio.LimitOverrunError:
            raise _HttpError(HTTPStatus.REQUEST_HEADER_FIELDS_TOO_LARGE, "Headers too large.") from None
        if len(raw_head) > MAX_HEADER_BYTES:
            raise _HttpError(HTTPStatus.REQUEST_HEADER_FIELDS_TOO_LARGE, "Headers too large.")
        lines = raw_head[:-4].decode("latin-1").split("\r\n")
        if not lines:
            return None
        parts = lines[0].split(" ")
        if len(parts) != 3 or not parts[2].startswith("HTTP/1."):
            raise _HttpError(HTTPStatus.BAD_REQUEST, "Malformed HTTP request line.")
        method, target, _version = parts
        headers: dict[str, str] = {}
        for line in lines[1:]:
            if ":" not in line:
                raise _HttpError(HTTPStatus.BAD_REQUEST, "Malformed HTTP header.")
            name, value = line.split(":", 1)
            headers[name.strip().lower()] = value.strip()
        path = urlsplit(target).path
        self._check(path, headers, "%s:%d" % writer.get_extra_info("sockname")[:2])
        if "transfer-encoding" in headers:
            raise _HttpError(HTTPStatus.LENGTH_REQUIRED, "Chunked request bodies are not supported.")
        length = 0
        if "content-length" in headers:
            try:
                length = int(headers["content-length"])
            except ValueError:
                raise _HttpError(HTTPStatus.BAD_REQUEST, "Invalid Content-Length.") from None
            if length < 0 or length > (MAX_MESSAGE if path != "/api/sign-in" else MAX_SIGN_IN):
                raise _HttpError(HTTPStatus.CONTENT_TOO_LARGE, "Request body too large.")
        body = b""
        if length:
            try:
                body = await asyncio.wait_for(reader.readexactly(length), READ_TIMEOUT)
            except asyncio.IncompleteReadError:
                return None
        return method.upper(), target, headers, body

    async def _dispatch(
        self, method: str, target: str, headers: dict[str, str], body: bytes, writer: asyncio.StreamWriter, keep_alive: bool
    ) -> bool:
        parsed = urlsplit(target)
        path = parsed.path
        query = parse_qs(parsed.query, keep_blank_values=True)

        if path.startswith("/api/"):
            return await self._handle_api(method, path, query, headers, body, writer, keep_alive)

        if path == MCP and method == "POST":
            await self._handle_mcp(headers, body, writer)
            return True
        if method not in ("GET", "HEAD") or path == MCP:
            raise _HttpError(HTTPStatus.METHOD_NOT_ALLOWED, "Method not allowed.")
        await self._serve_static(path, writer, head_only=(method == "HEAD"), keep_alive=keep_alive)
        return False

    async def _handle_api(
        self,
        method: str,
        path: str,
        query: dict[str, list[str]],
        headers: dict[str, str],
        body: bytes,
        writer: asyncio.StreamWriter,
        keep_alive: bool,
    ) -> bool:
        hub = self.hub
        segments = [unquote(part) for part in path.strip("/").split("/")]
        # segments[0] == "api"
        try:
            if segments == ["api", "sign-in"] and method == "POST":
                token = hub.store.pair(str(self._parse_json(body)["code"]), "Web browser")
                if not token:
                    raise RpcError(rpc.UNAUTHORIZED, "The link is used or expired.")
                await self._send_json(writer, HTTPStatus.OK, {"token": token}, keep_alive=keep_alive)
                return False

            if segments == ["api", "info"] and method == "GET":
                hub.store.device_seen(self._device(headers)["id"])
                payload = {
                    **describe(hub.store),
                    "agent": self._agent_state(),
                    "agents": [{"id": id, "name": hub.name(id) or id} for id in hub.profiles],
                }
                await self._send_json(writer, HTTPStatus.OK, payload, keep_alive=keep_alive)
                return False

            if segments == ["api", "folders"] and method == "GET":
                box = hub.sandbox
                folders = [{"cwd": cwd, "folder": box.name(cwd)} for cwd in box.folders()] if box else []
                await self._send_json(writer, HTTPStatus.OK, {"folders": folders}, keep_alive=keep_alive)
                return False

            if segments == ["api", "sessions"]:
                if method == "GET":
                    await self._send_json(writer, HTTPStatus.OK, {"sessions": await hub.list_sessions()}, keep_alive=keep_alive)
                    return False
                if method == "POST":
                    data = self._parse_json(body)
                    cwd = data["cwd"]
                    if not isinstance(cwd, str) or not cwd:
                        raise KeyError("cwd")
                    agent = data.get("agent")
                    if agent is not None and not isinstance(agent, str):
                        raise TypeError("agent")
                    created = await hub.new_session(cwd, agent)
                    await self._send_json(writer, HTTPStatus.CREATED, created, keep_alive=keep_alive)
                    return False

            if segments == ["api", "sessions", "stream"] and method == "GET":
                await self._while_signed_in(headers, self._stream_sessions(writer))
                return True

            if len(segments) >= 3 and segments[:2] == ["api", "sessions"]:
                session_id = segments[2]
                rest = segments[3:]

                if rest == [] and method == "DELETE":
                    await hub.delete(session_id)
                    await self._send_json(writer, HTTPStatus.OK, {}, keep_alive=keep_alive)
                    return False

                if rest == ["rename"] and method == "POST":
                    data = self._parse_json(body)
                    title = data["title"]
                    if not isinstance(title, str):
                        raise TypeError("title")
                    await self._send_json(writer, HTTPStatus.OK, hub.rename(session_id, title), keep_alive=keep_alive)
                    return False

                if rest == ["events"] and method == "GET":
                    after = self._parse_int(query.get("after", ["0"])[0], "after")
                    opened = await hub.open(session_id)
                    reset = after > hub.store.last_seq(session_id)
                    cursor = 0 if reset else after
                    events = []
                    while batch := hub.store.events(session_id, cursor, BATCH):
                        for row in batch:
                            cursor = row["seq"]
                            events.append({"seq": cursor, "ts": row["ts"], "update": json.loads(row["data"])})
                    await self._send_json(writer, HTTPStatus.OK, {**opened, "reset": reset, "events": events}, keep_alive=keep_alive)
                    return False

                if rest == ["stream"] and method == "GET":
                    after_raw = headers.get("last-event-id") or query.get("after", ["0"])[0]
                    after = self._parse_int(after_raw, "after")
                    await self._while_signed_in(headers, self._stream_session(writer, session_id, after))
                    return True

                if rest == ["prompt"] and method == "POST":
                    data = self._parse_json(body)
                    prompt = data["prompt"]
                    if not isinstance(prompt, list):
                        raise TypeError("prompt")
                    message_id = data.get("messageId")
                    if message_id is not None and not isinstance(message_id, str):
                        raise TypeError("messageId")
                    answer = await hub.prompt(session_id, prompt, message_id)
                    await self._send_json(writer, HTTPStatus.OK, answer, keep_alive=keep_alive)
                    return False

                if rest == ["cancel"] and method == "POST":
                    await hub.cancel(session_id)
                    await self._send_json(writer, HTTPStatus.OK, {}, keep_alive=keep_alive)
                    return False

                if rest == ["refresh"] and method == "POST":
                    opened = await hub.open(session_id)
                    await self._send_json(writer, HTTPStatus.OK, opened, keep_alive=keep_alive)
                    return False

                if rest == ["options"]:
                    if method == "GET":
                        await self._send_json(writer, HTTPStatus.OK, await hub.options(session_id), keep_alive=keep_alive)
                        return False
                    if method == "POST":
                        data = self._parse_json(body)
                        config_id, value = data["configId"], data["value"]
                        if not isinstance(config_id, str) or not isinstance(value, str):
                            raise TypeError("configId/value")
                        updated = await hub.set_option(session_id, config_id, value)
                        await self._send_json(writer, HTTPStatus.OK, updated, keep_alive=keep_alive)
                        return False

                if rest == ["usage"] and method == "GET":
                    await self._send_json(writer, HTTPStatus.OK, {"limits": await hub.usage(session_id)}, keep_alive=keep_alive)
                    return False

                if rest == ["picture"] and method == "GET":
                    blob = query.get("blob", [None])[0] or None
                    pic_path = query.get("path", [None])[0] or None
                    height_raw = query.get("height", [None])[0] or None
                    if not blob and not pic_path:
                        raise KeyError("path")
                    height = self._parse_int(height_raw, "height") if height_raw is not None else None
                    mime_type, data = await hub.picture_bytes(session_id, path=pic_path, blob=blob, height=height)
                    cache = "private, max-age=31536000, immutable" if blob else "no-cache"
                    await self._send_bytes(writer, HTTPStatus.OK, mime_type, data, extra={"Cache-Control": cache}, keep_alive=keep_alive)
                    return False

                if len(rest) == 2 and rest[0] == "permissions" and method == "POST":
                    request_id = rest[1]
                    data = self._parse_json(body)
                    option_id = data["optionId"]
                    if not isinstance(option_id, str):
                        raise TypeError("optionId")
                    hub.answer_permission(session_id, request_id, option_id)
                    await self._send_json(writer, HTTPStatus.OK, {}, keep_alive=keep_alive)
                    return False

            raise _HttpError(HTTPStatus.NOT_FOUND, f"No such endpoint: {method} {path}")
        except _HttpError:
            raise
        except RpcError as exc:
            await self._send_json(writer, _rpc_status(exc.code), {"error": exc.to_json()}, keep_alive=keep_alive)
            return False
        except (KeyError, TypeError, ValueError) as exc:
            log.warning("bad web request %s %s: %r", method, path, exc)
            await self._send_json(
                writer,
                HTTPStatus.BAD_REQUEST,
                {"error": {"code": rpc.INVALID_PARAMS, "message": "Missing or malformed parameters."}},
                keep_alive=keep_alive,
            )
            return False
        except TimeoutError:
            await self._send_json(
                writer,
                HTTPStatus.SERVICE_UNAVAILABLE,
                {"error": {"code": rpc.AGENT_UNAVAILABLE, "message": "The agent did not answer in time."}},
                keep_alive=keep_alive,
            )
            return False

    async def _handle_mcp(self, headers: dict[str, str], body: bytes, writer: asyncio.StreamWriter) -> None:
        machines = self.hub.machines
        assert machines
        try:
            message = self._parse_json(body)
        except (ValueError, TypeError) as exc:
            raise _HttpError(HTTPStatus.BAD_REQUEST, str(exc), rpc.INVALID_REQUEST) from None
        with machines.calling():
            answer = await machines.answer(message, self.hub.tokens.get(self._token(headers) or ""))
            if answer is None:
                await self._send_bytes(writer, HTTPStatus.ACCEPTED, "application/json", b"", keep_alive=False)
            else:
                await self._send_json(writer, HTTPStatus.OK, answer, keep_alive=False)

    async def _while_signed_in(self, headers: dict[str, str], stream) -> None:
        async def watch() -> None:
            while self._device(headers):
                await asyncio.sleep(REVOCATION_CHECK)

        tasks = [asyncio.create_task(stream), asyncio.create_task(watch())]
        try:
            await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            if tasks[0].done():
                tasks[0].result()
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)

    async def _stream_sessions(self, writer: asyncio.StreamWriter) -> None:
        hub = self.hub
        dirty: set[str | None] = set()
        wake = asyncio.Event()

        def on_change(id: str | None) -> None:
            dirty.add(id)
            wake.set()

        hub.listeners.add(on_change)
        try:
            sessions = await hub.list_sessions()
            await self._start_sse(writer)
            writer.write(_sse_frame("sessions", {"sessions": sessions, "agent": self._agent_state()}))
            await writer.drain()
            while True:
                try:
                    await asyncio.wait_for(wake.wait(), PING_INTERVAL)
                except TimeoutError:
                    writer.write(b": ping\n\n")
                    await writer.drain()
                    continue
                wake.clear()
                batch, dirty = dirty, set()
                for id in batch:
                    if id is None:
                        writer.write(_sse_frame("agent", self._agent_state()))
                    elif summary := hub.summary(id):
                        writer.write(_sse_frame("changed", {"session": summary}))
                    else:
                        writer.write(_sse_frame("deleted", {"sessionId": id}))
                await writer.drain()
        finally:
            hub.listeners.discard(on_change)

    async def _stream_session(self, writer: asyncio.StreamWriter, session_id: str, after: int) -> None:
        hub = self.hub
        opened = hub.open_soon(session_id) or await hub.open(session_id)
        reset = after > hub.store.last_seq(session_id)
        cursor = 0 if reset else after
        meta_dirty: set[str | None] = set()
        meta_wake = asyncio.Event()

        def on_change(id: str | None) -> None:
            if id is None or id == session_id:
                meta_dirty.add(id)
                meta_wake.set()

        hub.listeners.add(on_change)
        tasks: set[asyncio.Task] = set()
        write_lock = asyncio.Lock()

        async def send(frame: bytes) -> None:
            async with write_lock:
                writer.write(frame)
                await writer.drain()

        try:
            await self._start_sse(writer)
            await send(_sse_frame("init", {**opened, "reset": reset}))

            async def pump_events() -> None:
                nonlocal cursor
                while hub.store.session(session_id):
                    frames = []
                    for row in hub.store.events(session_id, cursor, BATCH):
                        cursor = row["seq"]
                        payload = {"seq": cursor, "ts": row["ts"], "update": json.loads(row["data"])}
                        frames.append(_sse_frame("update", payload, id=cursor))
                    if frames:
                        await send(b"".join(frames))
                    else:
                        await hub.wait_for_events(session_id, cursor)

            async def pump_meta() -> None:
                while True:
                    try:
                        await asyncio.wait_for(meta_wake.wait(), PING_INTERVAL)
                    except TimeoutError:
                        await send(b": ping\n\n")
                        continue
                    meta_wake.clear()
                    batch = set(meta_dirty)
                    meta_dirty.clear()
                    frames = []
                    deleted = False
                    for id in batch:
                        if id is None:
                            frames.append(_sse_frame("agent", self._agent_state()))
                        elif summary := hub.summary(session_id):
                            frames.append(_sse_frame("session", {"session": summary}))
                        else:
                            frames.append(_sse_frame("deleted", {"sessionId": session_id}))
                            deleted = True
                    if frames:
                        await send(b"".join(frames))
                    if deleted:
                        return

            events_task = spawn(tasks, pump_events())
            meta_task = spawn(tasks, pump_meta())
            _done, pending = await asyncio.wait({events_task, meta_task}, return_when=asyncio.FIRST_COMPLETED)
            for each in pending:
                each.cancel()
            await asyncio.gather(*pending, return_exceptions=True)
            for each in _done:
                if not each.cancelled() and (exc := each.exception()):
                    raise exc
        finally:
            hub.listeners.discard(on_change)
            for task in list(tasks):
                task.cancel()

    async def _serve_static(self, path: str, writer: asyncio.StreamWriter, *, head_only: bool, keep_alive: bool) -> None:
        rel = "index.html" if path in ("", "/") else path.lstrip("/")
        candidate = (self.static_dir / rel).resolve()
        if not candidate.is_relative_to(self.static_dir) or not candidate.is_file():
            raise _HttpError(HTTPStatus.NOT_FOUND, "Not found.")
        mime = MIME_TYPES.get(candidate.suffix.lower()) or mimetypes.guess_type(candidate.name)[0] or "application/octet-stream"
        data = candidate.read_bytes()
        extra = {"Cache-Control": "no-cache", "Content-Security-Policy": CSP}
        await self._send_bytes(writer, HTTPStatus.OK, mime, b"" if head_only else data, content_length=len(data), extra=extra, keep_alive=keep_alive)

    async def _start_sse(self, writer: asyncio.StreamWriter) -> None:
        head = (
            "HTTP/1.1 200 OK\r\n"
            "Content-Type: text/event-stream; charset=utf-8\r\n"
            "Cache-Control: no-cache\r\n"
            "X-Content-Type-Options: nosniff\r\n"
            "Connection: close\r\n"
            "\r\n"
        )
        writer.write(head.encode("ascii"))
        await writer.drain()

    async def _send_json(self, writer: asyncio.StreamWriter, status: HTTPStatus, payload, *, keep_alive: bool) -> None:
        await self._send_bytes(
            writer, status, "application/json; charset=utf-8", _json_bytes(payload), extra={"Cache-Control": "no-store"}, keep_alive=keep_alive
        )

    async def _send_bytes(
        self,
        writer: asyncio.StreamWriter,
        status: HTTPStatus,
        content_type: str,
        body: bytes,
        *,
        content_length: int | None = None,
        extra: dict[str, str] | None = None,
        keep_alive: bool,
    ) -> None:
        length = len(body) if content_length is None else content_length
        headers = {
            "Content-Type": content_type,
            "Content-Length": str(length),
            "X-Content-Type-Options": "nosniff",
            "Referrer-Policy": "no-referrer",
            "Connection": "keep-alive" if keep_alive else "close",
            **(extra or {}),
        }
        head = f"HTTP/1.1 {status.value} {status.phrase}\r\n" + "".join(f"{k}: {v}\r\n" for k, v in headers.items()) + "\r\n"
        writer.write(head.encode("ascii") + body)
        await writer.drain()

    def _agent_state(self) -> dict:
        return {"ready": self.hub.agent.ready, **self.hub.agent.info.get("agentInfo", {})}

    @staticmethod
    def _parse_json(body: bytes) -> dict:
        if not body:
            return {}
        try:
            data = json.loads(body)
        except ValueError as exc:
            raise ValueError("Invalid JSON body.") from exc
        if not isinstance(data, dict):
            raise TypeError("Expected JSON object.")
        return data

    @staticmethod
    def _parse_int(value: str, name: str) -> int:
        try:
            return int(value)
        except ValueError as exc:
            raise ValueError(f"Invalid integer for {name}.") from exc


class RunningWebServer:
    """Wrapper matching `websockets.Server`'s close/wait_closed interface."""

    def __init__(self, server: asyncio.Server, handler: WebServer):
        self._server = server
        self._handler = handler

    @property
    def sockets(self):
        return self._server.sockets

    def close(self) -> None:
        self._server.close()

    async def wait_closed(self) -> None:
        await self._handler.close()
        await self._server.wait_closed()


async def start_web_server(hub: Hub, port: int, *, static_dir: Path | None = None, listening: int | None = None) -> RunningWebServer:
    """On 127.0.0.1:port, or on a socket that listens already: the file descriptor that another yondd has left us."""
    handler = WebServer(hub, static_dir=static_dir)
    where = {"host": "127.0.0.1", "port": port} if listening is None else {"sock": socket.socket(fileno=listening)}
    server = await asyncio.start_server(handler.handle_client, **where)
    hub.mcp_url = f"http://127.0.0.1:{server.sockets[0].getsockname()[1]}{MCP}"
    return RunningWebServer(server, handler)
