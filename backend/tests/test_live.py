"""The real daemon with the real agent. Uses a little of your agy quota: YOND_LIVE=1 uv run pytest tests/test_live.py -s"""

import asyncio
import hashlib
import os
import signal
import ssl
import subprocess
import sys
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import pytest
from conftest import Phone
from websockets.asyncio.client import connect

pytestmark = [pytest.mark.skipif("YOND_LIVE" not in os.environ, reason="uses the real agent"), pytest.mark.timeout(100)]
YONDD = Path(sys.executable).with_name("yondd")


def children(pid: int) -> list[int]:
    return [int(p) for p in subprocess.run(["pgrep", "-P", str(pid)], capture_output=True, text=True).stdout.split()]


async def test_live(tmp_path):
    env = os.environ | {"YOND_HOME": str(tmp_path / "home"), "XDG_CONFIG_HOME": str(tmp_path / "config")}
    project = tmp_path / "project"
    project.mkdir()
    (tmp_path / "config/yondd").mkdir(parents=True)
    (tmp_path / "config/yondd/config.toml").write_text(f'root = "{project}"\n')
    daemon = subprocess.Popen([YONDD, "run", "--host", "127.0.0.1", "--port", "7459"], env=env)
    try:
        await asyncio.sleep(2)
        printed = subprocess.run([YONDD, "pair", "--address", "127.0.0.1"], env=env, capture_output=True, text=True, check=True).stdout
        link = parse_qs(urlsplit(next(line for line in printed.splitlines() if line.startswith("yond://"))).query)
        trusting = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        trusting.check_hostname, trusting.verify_mode = False, ssl.CERT_NONE
        async with connect(f"wss://{link['host'][0]}", ssl=trusting) as connection:
            seen = connection.transport.get_extra_info("ssl_object").getpeercert(binary_form=True)
            assert hashlib.sha256(seen).hexdigest() == link["fp"][0]
            phone = Phone(connection)
            await phone.call("_yond/pair", code=link["code"][0], name="live test")
            session = (await phone.call("session/new", cwd=str(project)))["session"]["sessionId"]
            await phone.call("_yond/session/subscribe", sessionId=session)

            async def turn(text):
                before = len(phone.updates(session))
                running = phone.prompt(session, text, timeout=60)
                answered = 0
                while not running.done():
                    await asyncio.sleep(0.05)
                    asked = [u["update"] for u in phone.updates(session)[before:] if u["update"]["sessionUpdate"] == "_yond/permission_requested"]
                    for request in asked[answered:]:
                        allow = next(o for o in request["options"] if o["kind"] == "allow_once")
                        await phone.call("_yond/permission/answer", sessionId=session, requestId=request["requestId"], optionId=allow["optionId"])
                        answered += 1
                await asyncio.sleep(0.2)
                print(text, "->", [u["update"]["sessionUpdate"] for u in phone.updates(session)[before:]])
                return running.result(), answered

            answer, asked = await turn("Remember the word heron. Run the shell command `touch made-by-agent` and then reply with: done")
            assert answer["result"]["stopReason"] == "end_turn"
            assert asked >= 1 and (project / "made-by-agent").exists()

            limits = (await phone.call("_yond/usage", sessionId=session))["limits"]
            print(limits)
            assert sorted(limit["kind"] for limit in limits) == ["session", "week"] and all(limit["resetsAt"] or limit["remaining"] == 100 for limit in limits)
            assert any(u["update"]["sessionUpdate"] == "usage_update" for u in phone.updates(session))

            [agent] = children(daemon.pid)
            os.kill(agent, signal.SIGKILL)
            await phone.until(lambda p: [n["params"]["ready"] for n in p.notes if n["method"] == "_yond/agent"][-2:] == [False, True])

            await turn("Which word did I ask you to remember? Reply with only that word.")
            said = "".join(u["update"]["content"]["text"] for u in phone.updates(session)[-6:] if u["update"]["sessionUpdate"] == "agent_message_chunk")
            assert "heron" in said.lower()
            assert (await phone.call("_yond/usage", sessionId=session))["limits"]  # resumed
    finally:
        daemon.send_signal(signal.SIGTERM)
        assert daemon.wait(10) == 0
