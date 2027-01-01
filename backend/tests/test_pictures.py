import base64
import io
import json
import os

import pytest
from PIL import Image

from yondd.agents import agy
from yondd.pictures import NoPicture, carry_over, prepare, read


def png(width=40, height=20, color="red", **more):
    file = io.BytesIO()
    Image.new(more.pop("mode", "RGB"), (width, height), color).save(file, more.pop("format", "PNG"), **more)
    return file.getvalue()


def block(data):
    return {"type": "image", "mimeType": "image/png", "data": base64.b64encode(data).decode()}


def opened(answer):
    return Image.open(io.BytesIO(base64.b64decode(answer["data"])))


def test_small_versions():
    for data, size in ((png(4000, 2000), (400, 200)), (png(9000, 100), (600, 7)), (png(30, 20), (30, 20)), (png(200, 4000, mode="P", color=1), (10, 200))):
        mime_type, small = prepare(data, 200)
        assert (mime_type, Image.open(io.BytesIO(small)).size) == ("image/webp", size)
    turned = Image.Exif()
    turned[0x0112] = 6  # as phones hold them
    assert Image.open(io.BytesIO(prepare(png(400, 200, format="JPEG", exif=turned), 100)[1])).size == (50, 100)
    see_through = Image.open(io.BytesIO(prepare(png(mode="RGBA", color=(255, 0, 0, 0)), 100)[1]))
    assert see_through.mode == "RGBA" and see_through.getpixel((0, 0))[3] == 0
    data = png()
    assert prepare(data, None) == ("image/png", data)


@pytest.mark.parametrize("data", [b"", b"secret", b"<svg/>", png()[:60], png(format="TIFF")])
def test_what_is_no_picture(data):
    with pytest.raises(NoPicture):
        prepare(data, 100)


def test_where_files_may_be(tmp_path):
    for folder in ("prj/a", "other", "tmp/b"):
        (tmp_path / folder).mkdir(parents=True)
    prj, tmp = tmp_path / "prj", tmp_path / "tmp"
    for name in ("prj/a/x.png", "prj/a b.png", "other/x.png", "tmp/b/x.png"):
        (tmp_path / name).write_text(name)
    (prj / "link.png").symlink_to(tmp_path / "other/x.png")
    (prj / "folder").symlink_to(tmp_path / "other")
    (tmp / "link.png").symlink_to("/etc/hostname")
    os.mkfifo(prj / "pipe.png")

    def get(name, *more):
        return read(name, str(prj / "a"), [prj, *more], tmp).decode()

    for name in ("x.png", "../a/x.png", str(prj / "a/x.png"), f"file://{prj}/a/x.png"):
        assert get(name) == "prj/a/x.png"
    assert get(f"file://{prj}/a%20b.png") == get(f"{prj}/a b.png") == "prj/a b.png"
    assert get("/tmp/b/x.png") == "tmp/b/x.png"
    for name in (f"{tmp_path}/other/x.png", f"{prj}/link.png", f"{prj}/folder/x.png", "../../other/x.png", "/tmp/link.png", "/tmp/../etc/hostname", "/etc/hostname"):
        with pytest.raises(NoPicture):
            get(name)
    with pytest.raises(NoPicture, match="may not show"):
        get("/etc/hostname")
    assert get(f"{prj}/folder/x.png", tmp_path / "other") == "other/x.png"
    for name in ("nothing.png", "/tmp/nothing.png", f"{prj}/pipe.png", str(prj)):
        with pytest.raises(NoPicture, match="no longer there"):
            get(name)


def test_carrying_over():
    def said(text, id=None, kind="user"):
        return {"sessionUpdate": f"{kind}_message_chunk", "messageId": id, "content": {"type": "text", "text": text}}

    def picture(name, id):
        return {"sessionUpdate": "user_message_chunk", "messageId": id, "content": {"type": "image", "_meta": {"blob": name}}}

    old = [said("go", "1"), said("ok", kind="agent"), said("go", "2"), picture("a", "2"), picture("b", "2"), said("see", "3"), picture("c", "3")]
    new = [said("other"), said("go"), said("ok", kind="agent"), said("see"), said("go")]
    after = carry_over(old, new)
    assert [u["content"].get("text") or u["content"]["_meta"]["blob"] for u in after] == ["other", "go", "a", "b", "ok", "see", "c", "go"]
    assert carry_over(after, new) == after
    assert carry_over(old[:1], new) == new
    assert carry_over(after, after) == after  # from an agent that does not leave them out


async def test_sending_and_getting_them(daemon):
    data, other = png(900, 600), png(color="blue")
    async with daemon.running(), daemon.phone() as phone:
        session = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        await phone.call("session/prompt", sessionId=session, prompt=[{"type": "text", "text": "hello"}, block(data), block(other)])
        await phone.call("session/prompt", sessionId=session, prompt=[block(data)])
        events = [json.loads(event["data"]) for event in daemon.store.events(session, 0, -1)]
        said = "".join(e["content"]["text"] for e in events if e["sessionUpdate"] == "agent_message_chunk")
        assert said == "you said hello +2you said  +1"
        kept = [e["content"] for e in events if e.get("content", {}).get("type") == "image"]
        assert len(kept) == 3 and kept[0] == kept[2] and not any("data" in each for each in kept)
        blob = kept[0]["_meta"]["blob"]
        whole = await phone.call("_yond/picture", sessionId=session, blob=blob)
        assert base64.b64decode(whole["data"]) == data and whole["mimeType"] == "image/png"
        assert opened(await phone.call("_yond/picture", sessionId=session, blob=blob, height=100)).size == (150, 100)

        # It goes on in a terminal. The agent tells it all again, without the pictures.
        daemon.hub._mark = lambda id: "new"
        await phone.call("_yond/session/refresh", sessionId=session)
        events = [json.loads(event["data"]) for event in daemon.store.events(session, 0, -1)]
        assert events[0]["sessionUpdate"] == "_yond/history_replaced"
        assert [e["content"]["_meta"]["blob"] for e in events if e.get("content", {}).get("type") == "image"][:2] == [each["_meta"]["blob"] for each in kept[:2]]

        (daemon.project / "shot.png").write_bytes(data)
        assert opened(await phone.call("_yond/picture", sessionId=session, path="shot.png", height=100)).size == (150, 100)
        second = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        for wrong in ({"path": "/etc/hostname"}, {"path": "no.png"}, {"blob": "no"}):
            assert (await phone.error("_yond/picture", sessionId=session, **wrong))["code"] == -32002
        assert (await phone.error("_yond/picture", sessionId=second, blob=blob))["code"] == -32002
        for wrong in ({}, {"path": "shot.png", "height": "x"}):
            assert (await phone.error("_yond/picture", sessionId=session, **wrong))["code"] == -32602
        await phone.call("_yond/session/delete", sessionId=session)
        assert daemon.store.blob(session, blob) is None


def test_pictures_from_tools(daemon):
    from yondd.hub import Hub
    from yondd.store import Store

    hub = Hub(Store(daemon.path / "db"), [agy(["true"])])
    text = {"type": "content", "content": {"type": "text", "text": "x"}}
    after = hub._slim("s", {"sessionUpdate": "tool_call", "content": [text, {"type": "content", "content": block(png())}]})
    assert after["content"][0] == text
    assert hub.store.blob("s", after["content"][1]["content"]["_meta"]["blob"]) == png()
    broken = {"sessionUpdate": "user_message_chunk", "content": {"type": "image", "data": "?"}}
    assert hub._slim("s", broken) == broken
