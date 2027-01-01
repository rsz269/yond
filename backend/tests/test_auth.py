import asyncio
import hashlib
import json
import ssl

import pytest
from conftest import Phone
from websockets.asyncio.client import connect, unix_connect
from websockets.exceptions import ConnectionClosed, InvalidStatus

from yondd import cli, server, tls
from yondd.store import Store


async def test_pairing_gives_a_token_that_works(daemon):
    async with daemon.running():
        async with connect(daemon.url) as connection:
            phone = Phone(connection)
            paired = await phone.call("_yond/pair", code=daemon.store.create_pairing_code(), name="Pixel")
            await phone.call("initialize")  # the same connection goes on
        async with daemon.phone(paired["token"]) as phone:
            assert (await phone.call("initialize"))["_meta"]["serverId"] == paired["serverId"]
        assert [d["name"] for d in daemon.store.devices()] == ["Pixel"]


async def test_codes_work_once_and_expire(daemon):
    async with daemon.running():
        used = daemon.store.create_pairing_code()
        assert daemon.store.pair(used, "first")
        for code in (used, daemon.store.create_pairing_code(ttl=-1), "guess"):
            async with connect(daemon.url) as connection:
                assert (await Phone(connection).error("_yond/pair", code=code, name="x"))["code"] == -32011
        assert len(daemon.store.devices()) == 1


@pytest.mark.parametrize("message", ['{"jsonrpc":"2.0","id":1,"method":"session/list"}', "[]", "nonsense", '{"method":"_yond/pair"}'])
async def test_nothing_else_works_without_a_token(daemon, message):
    async with daemon.running(), connect(daemon.url) as connection:
        await connection.send(message)
        assert "error" in json.loads(await connection.recv())
        with pytest.raises(ConnectionClosed):
            await connection.recv()


@pytest.mark.parametrize("header", ["Bearer wrong", "Bearer ", "", "Basic abc"])
async def test_bad_tokens_are_refused(daemon, header):
    async with daemon.running():
        with pytest.raises(InvalidStatus) as refused:
            await connect(daemon.url, additional_headers={"Authorization": header})
        assert refused.value.response.status_code == 401


async def test_web_pages_are_refused(daemon):
    async with daemon.running():
        with pytest.raises(InvalidStatus) as refused:
            await connect(daemon.url, origin="https://evil.example")
        assert refused.value.response.status_code == 403


async def test_revoking_disconnects(daemon):
    async with daemon.running():
        token = daemon.token()
        async with daemon.phone(token) as phone:
            await phone.call("initialize")
            other = Store(daemon.path / "yondd.db")  # as `yondd revoke` does, from another process
            assert other.revoke(other.devices()[0]["id"])
            await asyncio.wait_for(phone.connection.wait_closed(), 5)
            assert phone.connection.close_code == 4401
        with pytest.raises(InvalidStatus):
            await connect(daemon.url, additional_headers={"Authorization": f"Bearer {token}"})


async def test_the_same_user_needs_no_pairing(daemon, tmp_path):
    path = tmp_path / "s.sock"
    async with daemon.running():
        listening = await server.start_local_server(daemon.hub, path)
        assert path.stat().st_mode & 0o777 == 0o600
        async with unix_connect(str(path)) as connection:
            assert (await Phone(connection).call("initialize"))["agentInfo"]["name"] == "yondd"
        listening.close()
        await listening.wait_closed()


async def test_other_users_are_refused_locally(daemon, tmp_path, monkeypatch):
    async with daemon.running():
        listening = await server.start_local_server(daemon.hub, tmp_path / "s.sock")
        monkeypatch.setattr(server, "peer_uid", lambda _: 12345)
        with pytest.raises(InvalidStatus) as refused:
            await unix_connect(str(tmp_path / "s.sock"))
        assert refused.value.response.status_code == 403
        listening.close()
        await listening.wait_closed()


def test_ipv6_links():
    assert cli.pairing_link("fe80::1", 1, "C", "F") == "yond://pair?host=%5Bfe80::1%5D:1&code=C&fp=F"


def test_secrets_are_not_stored(tmp_path):
    store = Store(tmp_path / "db")
    code = store.create_pairing_code()
    token = store.pair(code, "phone")
    dump = "\n".join(store.db.iterdump())
    assert token not in dump and code not in dump


async def test_the_link_leads_to_the_certificate(tmp_path, monkeypatch, daemon):
    cert, key = tls.ensure_certificate(tmp_path)
    assert key.stat().st_mode & 0o077 == 0
    assert tls.ensure_certificate(tmp_path) == (cert, key)
    link = cli.pairing_link("192.168.1.5", 7458, "CODE", tls.fingerprint(cert))
    assert link.startswith("yond://pair?host=192.168.1.5:7458&code=CODE&fp=")

    async with daemon.running():
        listening = await server.start_server(daemon.hub, "127.0.0.1", 0, tls.server_context(cert, key))
        port = listening.sockets[0].getsockname()[1]
        trusting = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        trusting.check_hostname, trusting.verify_mode = False, ssl.CERT_NONE
        async with connect(f"wss://127.0.0.1:{port}", ssl=trusting) as connection:
            seen = connection.transport.get_extra_info("ssl_object").getpeercert(binary_form=True)
            assert hashlib.sha256(seen).hexdigest() == link.rpartition("=")[2]
        listening.close()
