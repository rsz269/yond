"""Tests for the localhost-only REST + SSE web backend and static client."""

import asyncio
import base64
import io
import json
from contextlib import asynccontextmanager

import pytest
from PIL import Image
from test_claude import Claude

from yondd import web

SIGNED_IN: dict[str, str] = {}  # the header that goes with every request, by default


async def http_request(
    port: int,
    method: str,
    path: str,
    *,
    body: bytes | dict | None = None,
    headers: dict[str, str] | None = None,
) -> tuple[int, dict[str, str], bytes]:
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    try:
        hdrs = {"Host": f"127.0.0.1:{port}", "Connection": "close"}
        hdrs.update(SIGNED_IN)
        raw = b""
        if isinstance(body, dict):
            raw = json.dumps(body).encode()
            hdrs["Content-Type"] = "application/json"
        elif isinstance(body, bytes):
            raw = body
        if raw:
            hdrs["Content-Length"] = str(len(raw))
        if headers:
            hdrs.update(headers)
        head = f"{method} {path} HTTP/1.1\r\n" + "".join(f"{k}: {v}\r\n" for k, v in hdrs.items()) + "\r\n"
        writer.write(head.encode("ascii") + raw)
        await writer.drain()
        status_head = await reader.readuntil(b"\r\n\r\n")
        lines = status_head[:-4].decode("latin-1").split("\r\n")
        status = int(lines[0].split(" ", 2)[1])
        resp_headers = {k.lower(): v.strip() for k, v in (line.split(":", 1) for line in lines[1:])}
        resp_body = await reader.read()
        return status, resp_headers, resp_body
    finally:
        writer.close()
        await writer.wait_closed()


@asynccontextmanager
async def open_sse(port: int, path: str, *, headers: dict[str, str] | None = None):
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    hdrs = {"Host": f"127.0.0.1:{port}", "Accept": "text/event-stream", **SIGNED_IN, **(headers or {})}
    head = f"GET {path} HTTP/1.1\r\n" + "".join(f"{k}: {v}\r\n" for k, v in hdrs.items()) + "\r\n"
    writer.write(head.encode("ascii"))
    await writer.drain()
    status_head = await reader.readuntil(b"\r\n\r\n")
    lines = status_head[:-4].decode("latin-1").split("\r\n")
    assert int(lines[0].split(" ", 2)[1]) == 200, lines[0]

    async def next_event(timeout: float = 10.0) -> tuple[str, dict, str | None]:
        async with asyncio.timeout(timeout):
            event_name = "message"
            event_id = None
            data_lines: list[str] = []
            while True:
                line = (await reader.readline()).decode("utf-8")
                if not line:
                    raise EOFError("SSE stream closed")
                line = line.rstrip("\r\n")
                if line == "":
                    if data_lines:
                        return event_name, json.loads("\n".join(data_lines)), event_id
                    event_name, event_id, data_lines = "message", None, []
                    continue
                if line.startswith(":"):
                    continue
                key, _, val = line.partition(":")
                val = val.lstrip(" ")
                if key == "event":
                    event_name = val
                elif key == "id":
                    event_id = val
                elif key == "data":
                    data_lines.append(val)

    try:
        yield next_event
    finally:
        writer.close()
        await writer.wait_closed()


@asynccontextmanager
async def web_daemon(daemon, **options):
    async with daemon.running(**options):
        srv = await web.start_web_server(daemon.hub, 0)
        port = srv.sockets[0].getsockname()[1]
        SIGNED_IN["Authorization"] = f"Bearer {daemon.store.pair(daemon.store.create_pairing_code(), 'test')}"
        try:
            yield port
        finally:
            srv.close()
            await srv.wait_closed()


async def test_static_files_and_security(daemon):
    async with web_daemon(daemon) as port:
        for path, mime in (
            ("/", "text/html"),
            ("/style.css", "text/css"),
            ("/app.js", "text/javascript"),
            ("/api.js", "text/javascript"),
            ("/i18n.js", "text/javascript"),
            ("/conversation.js", "text/javascript"),
            ("/markdown.js", "text/javascript"),
            ("/diff.js", "text/javascript"),
        ):
            status, headers, body = await http_request(port, "GET", path)
            assert status == 200 and headers["content-type"].startswith(mime) and len(body) > 0
            assert "content-security-policy" in headers

        # HEAD returns headers with empty body
        status, headers, body = await http_request(port, "HEAD", "/")
        assert status == 200 and int(headers["content-length"]) > 0 and body == b""

        # Path traversal and missing files return 404
        for bad in ("/../cli.py", "/%2e%2e/cli.py", "/does-not-exist.js"):
            status, _, _ = await http_request(port, "GET", bad)
            assert status == 404

        # Non-localhost Host rejected (DNS rebinding protection)
        status, _, _ = await http_request(port, "GET", "/api/info", headers={"Host": "evil.example:7459"})
        assert status == 403

        # Cross-origin Origin rejected
        status, _, _ = await http_request(port, "GET", "/api/info", headers={"Origin": "https://evil.example"})
        assert status == 403

        # Other servers on this computer are strangers too, and so is localhost, which may be ::1
        for headers in ({"Origin": "http://127.0.0.1:3000"}, {"Origin": "null"}, {"Host": f"localhost:{port}"}, {"Host": "127.0.0.1"}):
            assert (await http_request(port, "GET", "/api/info", headers=headers))[0] == 403
        assert (await http_request(port, "GET", "/api/info", headers={"Origin": f"http://127.0.0.1:{port}"}))[0] == 200


async def test_signing_in(daemon, monkeypatch):
    monkeypatch.setattr(web, "REVOCATION_CHECK", 0.05)
    async with web_daemon(daemon) as port:
        id = "x"
        calls = [
            ("GET", "/api/info"), ("GET", "/api/folders"), ("GET", "/api/sessions"), ("POST", "/api/sessions"), ("GET", "/api/sessions/stream"),
            ("DELETE", f"/api/sessions/{id}"), ("POST", f"/api/sessions/{id}/rename"), ("GET", f"/api/sessions/{id}/events"), ("GET", f"/api/sessions/{id}/stream"),
            ("POST", f"/api/sessions/{id}/prompt"), ("POST", f"/api/sessions/{id}/permissions/1"), ("GET", f"/api/sessions/{id}/picture?path=a"),
            ("GET", "/api/sign-in/"), ("GET", "//api/info"), ("GET", "/%61pi/info"),
        ]  # fmt: skip
        for token in ("", "Bearer", "Bearer ", "Bearer wrong", SIGNED_IN["Authorization"].removeprefix("Bearer ")):
            for method, path in calls:
                status, _, body = await http_request(port, method, path, headers={"Authorization": token})
                assert status in (401, 404) and b"serverId" not in body, (token, method, path)
                assert status == 401 or not path.startswith("/api/")

        # Refused before the body is read
        status, _, _ = await http_request(port, "POST", "/api/sessions", headers={"Authorization": "", "Content-Length": "9999999"})
        assert status == 401
        status, _, _ = await http_request(port, "POST", "/api/sign-in", headers={"Authorization": "", "Content-Length": "9999999"})
        assert status == 413

        code = daemon.store.create_pairing_code()
        assert (await http_request(port, "POST", "/api/sign-in", body={"code": "wrong"}, headers={"Authorization": ""}))[0] == 401
        assert (await http_request(port, "POST", "/api/sign-in", body={"code": code}, headers={"Origin": "http://127.0.0.1:3000"}))[0] == 403
        status, _, body = await http_request(port, "POST", "/api/sign-in", body={"code": code}, headers={"Authorization": ""})
        assert status == 200
        mine = {"Authorization": f"Bearer {json.loads(body)['token']}"}
        assert (await http_request(port, "POST", "/api/sign-in", body={"code": code}, headers={"Authorization": ""}))[0] == 401  # works once
        assert (await http_request(port, "GET", "/api/info", headers=mine))[0] == 200

        device = next(each for each in daemon.store.devices() if each["name"] == "Web browser")
        async with open_sse(port, "/api/sessions/stream", headers=mine) as next_event:
            await next_event()
            assert daemon.store.revoke(device["id"])
            with pytest.raises(EOFError):
                while True:
                    await next_event()
        assert (await http_request(port, "GET", "/api/info", headers=mine))[0] == 401


async def test_sessions_prompt_events_and_delete(daemon):
    async with web_daemon(daemon) as port:
        status, _, body = await http_request(port, "GET", "/api/info")
        assert status == 200
        info = json.loads(body)
        assert info["serverId"] and info["agents"]

        status, _, body = await http_request(port, "GET", "/api/folders")
        assert status == 200 and json.loads(body) == {"folders": []}

        # Create session
        status, _, body = await http_request(port, "POST", "/api/sessions", body={"cwd": str(daemon.project)})
        assert status == 201
        session_id = json.loads(body)["session"]["sessionId"]

        # List sessions
        status, _, body = await http_request(port, "GET", "/api/sessions")
        assert status == 200 and any(s["sessionId"] == session_id for s in json.loads(body)["sessions"])

        # Rename session
        status, _, body = await http_request(port, "POST", f"/api/sessions/{session_id}/rename", body={"title": "Custom name"})
        assert status == 200 and json.loads(body)["session"]["title"] == "Custom name"
        status, _, _ = await http_request(port, "POST", f"/api/sessions/{session_id}/rename", body={"title": "   "})
        assert status == 400

        # Send prompt with idempotent messageId
        prompt_body = {"prompt": [{"type": "text", "text": "hello"}], "messageId": "m-1"}
        status, _, body = await http_request(port, "POST", f"/api/sessions/{session_id}/prompt", body=prompt_body)
        assert status == 200 and json.loads(body)["stopReason"] == "end_turn"

        # Custom title stays after prompt
        status, _, body = await http_request(port, "GET", "/api/sessions")
        assert next(s for s in json.loads(body)["sessions"] if s["sessionId"] == session_id)["title"] == "Custom name"

        # Repeating same messageId is a no-op
        status, _, body = await http_request(port, "POST", f"/api/sessions/{session_id}/prompt", body=prompt_body)
        assert status == 200 and json.loads(body) == {}

        # Fetch events via REST
        status, _, body = await http_request(port, "GET", f"/api/sessions/{session_id}/events?after=0")
        assert status == 200
        ev_data = json.loads(body)
        assert not ev_data["reset"]
        kinds = [e["update"]["sessionUpdate"] for e in ev_data["events"]]
        assert "user_message_chunk" in kinds and "agent_message_chunk" in kinds and "_yond/turn_ended" in kinds
        last_seq = ev_data["events"][-1]["seq"]

        # Asking with after > last_seq triggers reset
        status, _, body = await http_request(port, "GET", f"/api/sessions/{session_id}/events?after={last_seq + 10}")
        assert status == 200 and json.loads(body)["reset"] is True

        # Refresh & usage
        status, _, _ = await http_request(port, "POST", f"/api/sessions/{session_id}/refresh", body={})
        assert status == 200
        status, _, body = await http_request(port, "GET", f"/api/sessions/{session_id}/usage")
        assert status == 200 and "limits" in json.loads(body)

        # Delete session
        status, _, _ = await http_request(port, "DELETE", f"/api/sessions/{session_id}")
        assert status == 200
        status, _, _ = await http_request(port, "GET", f"/api/sessions/{session_id}/events")
        assert status == 404


async def test_sse_streaming_permissions_options_and_cancel(daemon):
    async with web_daemon(daemon) as port:
        status, _, body = await http_request(port, "POST", "/api/sessions", body={"cwd": str(daemon.project)})
        assert status == 201
        session_id = json.loads(body)["session"]["sessionId"]

        # Options & _yond/accept_all + _yond/coalesce toggles
        status, _, body = await http_request(port, "GET", f"/api/sessions/{session_id}/options")
        assert status == 200
        opts = json.loads(body)["configOptions"]
        assert any(o["id"] == "_yond/accept_all" and o["currentValue"] == "off" for o in opts)
        assert any(o["id"] == "_yond/coalesce" and o["currentValue"] == "on" for o in opts)

        status, _, body = await http_request(
            port, "POST", f"/api/sessions/{session_id}/options", body={"configId": "_yond/coalesce", "value": "off"}
        )
        assert status == 200
        assert any(o["id"] == "_yond/coalesce" and o["currentValue"] == "off" for o in json.loads(body)["configOptions"])
        assert daemon.hub.summary(session_id)["_meta"].get("coalesce") is False

        status, _, body = await http_request(
            port, "POST", f"/api/sessions/{session_id}/options", body={"configId": "_yond/coalesce", "value": "on"}
        )
        assert status == 200
        assert "coalesce" not in daemon.hub.summary(session_id)["_meta"]

        status, _, body = await http_request(
            port, "POST", f"/api/sessions/{session_id}/options", body={"configId": "_yond/accept_all", "value": "on"}
        )
        assert status == 200
        assert any(o["id"] == "_yond/accept_all" and o["currentValue"] == "on" for o in json.loads(body)["configOptions"])

        status, _, _ = await http_request(
            port, "POST", f"/api/sessions/{session_id}/options", body={"configId": "_yond/accept_all", "value": "off"}
        )
        assert status == 200

        # Stream session events + answer permission
        async with open_sse(port, f"/api/sessions/{session_id}/stream?after=0") as next_event:
            ev, data, _ = await next_event()
            assert ev == "init" and data["session"]["sessionId"] == session_id

            prompt_task = asyncio.create_task(
                http_request(port, "POST", f"/api/sessions/{session_id}/prompt", body={"prompt": [{"type": "text", "text": "ask"}]})
            )
            request_id = None
            last_id = None
            while request_id is None:
                ev, data, eid = await next_event()
                if ev == "update":
                    last_id = eid
                    if data["update"].get("sessionUpdate") == "_yond/permission_requested":
                        request_id = data["update"]["requestId"]

            status, _, _ = await http_request(
                port, "POST", f"/api/sessions/{session_id}/permissions/{request_id}", body={"optionId": "yes"}
            )
            assert status == 200

            turn_ended = False
            while not turn_ended:
                ev, data, eid = await next_event()
                if ev == "update":
                    last_id = eid
                    if data["update"].get("sessionUpdate") == "_yond/turn_ended":
                        turn_ended = True
            status, _, body = await prompt_task
            assert status == 200 and json.loads(body)["stopReason"] == "end_turn"

        # Resume stream via Last-Event-ID and cancel a long turn
        async with open_sse(port, f"/api/sessions/{session_id}/stream", headers={"Last-Event-ID": last_id}) as next_event:
            ev, data, _ = await next_event()
            assert ev == "init" and data["reset"] is False
            wait_task = asyncio.create_task(
                http_request(port, "POST", f"/api/sessions/{session_id}/prompt", body={"prompt": [{"type": "text", "text": "wait"}]})
            )
            while True:
                ev, data, _ = await next_event()
                if ev == "update" and data["update"].get("sessionUpdate") == "agent_message_chunk":
                    break
            status, _, _ = await http_request(port, "POST", f"/api/sessions/{session_id}/cancel", body={})
            assert status == 200
            status, _, body = await wait_task
            assert status == 200 and json.loads(body)["stopReason"] == "cancelled"


async def test_sessions_list_sse_and_pictures(daemon):
    # Create a tiny valid PNG on disk in project
    buf = io.BytesIO()
    Image.new("RGB", (32, 16), (40, 120, 200)).save(buf, "PNG")
    png_bytes = buf.getvalue()
    (daemon.project / "sample.png").write_bytes(png_bytes)

    async with web_daemon(daemon) as port:
        async with open_sse(port, "/api/sessions/stream") as next_event:
            ev, data, _ = await next_event()
            assert ev == "sessions" and isinstance(data["sessions"], list)

            status, _, body = await http_request(port, "POST", "/api/sessions", body={"cwd": str(daemon.project)})
            assert status == 201
            session_id = json.loads(body)["session"]["sessionId"]

            while True:
                ev, data, _ = await next_event()
                if ev == "changed" and data["session"]["sessionId"] == session_id:
                    break

            # Send image attachment -> detached as blob
            prompt = [
                {"type": "text", "text": "see picture"},
                {"type": "image", "mimeType": "image/png", "data": base64.b64encode(png_bytes).decode()},
            ]
            status, _, _ = await http_request(port, "POST", f"/api/sessions/{session_id}/prompt", body={"prompt": prompt})
            assert status == 200

            status, _, body = await http_request(port, "GET", f"/api/sessions/{session_id}/events")
            blob = next(
                e["update"]["content"]["_meta"]["blob"]
                for e in json.loads(body)["events"]
                if e["update"].get("content", {}).get("type") == "image"
            )

            # Fetch blob original and thumbnail
            status, headers, raw = await http_request(port, "GET", f"/api/sessions/{session_id}/picture?blob={blob}")
            assert status == 200 and headers["content-type"] == "image/png" and raw == png_bytes
            assert "immutable" in headers["cache-control"]

            status, headers, thumb = await http_request(port, "GET", f"/api/sessions/{session_id}/picture?blob={blob}&height=16")
            assert status == 200 and headers["content-type"] == "image/webp" and len(thumb) > 0

            # Fetch file path picture
            status, headers, raw_file = await http_request(port, "GET", f"/api/sessions/{session_id}/picture?path=sample.png")
            assert status == 200 and headers["content-type"] == "image/png" and raw_file == png_bytes
            assert headers["cache-control"] == "no-cache"

            # Delete and observe deleted SSE event
            status, _, _ = await http_request(port, "DELETE", f"/api/sessions/{session_id}")
            assert status == 200
            while True:
                ev, data, _ = await next_event()
                if ev == "deleted" and data["sessionId"] == session_id:
                    break


async def test_streaming_at_once(daemon):
    """A conversation that has gone on elsewhere shows what we have, and says that the rest is coming."""
    claude = Claude(daemon.path)
    claude.write("c9", daemon.project, "one")
    async with web_daemon(daemon, others=[claude.profile]) as port:
        await http_request(port, "GET", "/api/sessions")
        await http_request(port, "GET", "/api/sessions/c9/events")
        claude.write("c9", daemon.project, "one", "two")
        async with open_sse(port, "/api/sessions/c9/stream?after=1") as next_event:
            event, data, _ = await next_event()
            assert event == "init" and data["session"]["_meta"]["lastSeq"] == 1
            seen = []
            while not (seen and seen[-1]["lastSeq"] == 2 and "updating" not in seen[-1]):
                event, data, _ = await next_event()
                if event == "session":
                    seen.append(data["session"]["_meta"])
            assert any(each.get("updating") for each in seen)
