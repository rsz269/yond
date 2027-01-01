"""
The yond binary against the real daemon with the fake agent:

    ./gradlew :cli:linkDebugExecutableLinuxX64
    uv run --project backend --with pyte pytest -c backend/pyproject.toml cli/tests
"""

import socket
import threading
import time


def test_locally_without_pairing(setup):
    assert setup.yond("status") == f"yondd 0.1.0 on {socket.gethostname()}\nagent: fake 1, ready\n"


def test_remotely(setup, tmp_path):
    assert "not paired" in setup.yond("--remote", "status", code=1)
    link = setup.link()
    assert "agent: fake 1, ready" in setup.yond("pair", link)
    assert (setup.config / "yond/server.json").stat().st_mode & 0o777 == 0o600
    assert "ready" in setup.yond("--remote", "status")
    assert "ready" in setup.yond("status", YOND_HOME=str(tmp_path))  # used where no daemon runs

    assert "used or expired" in setup.yond("pair", link, code=1)
    assert "ready" in setup.yond("--remote", "status")  # a failed pairing leaves the old one
    setup.yond("pair", setup.link())  # and a new one replaces it

    for device in setup.yondd("devices").splitlines():
        setup.yondd("revoke", device.split()[0])
    assert "no longer knows this computer" in setup.yond("--remote", "status", code=1)


def test_impostor(setup):
    link = setup.link()
    other = link[:-4] + ("1111" if link.endswith("0000") else "0000")
    assert "posing as it" in setup.yond("pair", other, code=1)
    setup.yond("pair", link)  # so the code was not given away


def test_mistakes(setup, tmp_path):
    assert "needs a terminal" in setup.yond(code=1)
    assert "not a pairing link" in setup.yond("pair", "https://example.com", code=1)
    assert "Usage:" in setup.yond("dance", code=1)
    assert "Usage:" in setup.yond("--help")
    (setup.config / "yond").mkdir()
    (setup.config / "yond/server.json").write_text("nonsense")
    assert "damaged" in setup.yond("--remote", "status", code=1)


def test_other_servers(setup, tmp_path):
    """Neither a dead socket file, nor silence, nor a server that hangs up is mistaken for the daemon."""
    dead = socket.socket(socket.AF_UNIX)
    dead.bind(str(tmp_path / "yondd.sock"))
    dead.close()
    assert "Could not reach" in setup.yond("status", YOND_HOME=str(tmp_path), code=1)

    with socket.create_server(("127.0.0.1", 0)) as server:
        threading.Thread(target=lambda: server.accept()[0].close(), daemon=True).start()
        link = f"yond://pair?host=127.0.0.1:{server.getsockname()[1]}&code=a&fp={'0' * 64}"
        assert "Could not reach" in setup.yond("pair", link, code=1)


def test_a_silent_server(setup):
    with socket.create_server(("127.0.0.1", 0)) as server:
        link = f"yond://pair?host=127.0.0.1:{server.getsockname()[1]}&code=a&fp={'0' * 64}"
        started = time.monotonic()
        assert "Could not reach" in setup.yond("pair", link, code=1)
        assert 9 < time.monotonic() - started < 13
