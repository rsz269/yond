"""
Pictures: those that the agent mentions, which are files on this computer, and those that are part of a conversation.

The latter come as base64 within an update. We keep them apart, as blobs, and leave only their id in the update, since
clients store updates and go through them each time a session is opened.
"""

import base64
import binascii
import hashlib
import io
import os
import stat
from collections.abc import Callable
from pathlib import Path
from urllib.parse import unquote

from . import rpc
from .rpc import RpcError

MAX_FILE = 30 * 1024 * 1024
MAX_PIXELS = 100_000_000
FORMATS = ("PNG", "JPEG", "GIF", "WEBP", "BMP")  # which Android can show too; the fewer decoders, the better
MAX_HEIGHT = 2000


class NoPicture(RpcError):
    def __init__(self, message: str):
        super().__init__(rpc.NOT_FOUND, message)


def detach(update: dict, keep: Callable[[str, bytes], None]) -> dict:
    """The update with `_meta: {blob: ID}` in place of each picture's data, which is given to `keep`."""
    content = update.get("content")
    if isinstance(content, dict):
        return update | {"content": _detach(content, keep)}
    if isinstance(content, list):  # a tool call's
        return update | {
            "content": [
                item | {"content": _detach(item["content"], keep)} if isinstance(item, dict) and isinstance(item.get("content"), dict) else item
                for item in content
            ]
        }
    return update


def _detach(block: dict, keep: Callable[[str, bytes], None]) -> dict:
    if block.get("type") != "image" or not isinstance(block.get("data"), str):
        return block
    try:
        data = base64.b64decode(block["data"], validate=True)
    except binascii.Error, ValueError:
        return block
    id = hashlib.sha256(data).hexdigest()
    keep(id, data)
    return {name: value for name, value in block.items() if name != "data"} | {"_meta": (block.get("_meta") or {}) | {"blob": id}}


def carry_over(old: list[dict], new: list[dict]) -> list[dict]:
    """Agents leave the user's pictures out when they repeat a conversation. This puts those of `old` back into `new`."""
    messages: list[tuple[str, list[dict]]] = []
    last: str | None = None  # the id of the message that goes on, which is empty if the agent has repeated it
    for update in old:
        if update.get("sessionUpdate") != "user_message_chunk":
            last = None
            continue
        id, content = update.get("messageId") or "", update.get("content") or {}
        is_picture = content.get("type") == "image"
        if id != last or (not id and not is_picture):  # those come with all their text at once
            messages.append(("", []))
        last = id
        text, pictures = messages[-1]
        if is_picture:
            pictures.append(content)
        else:
            messages[-1] = (text + content.get("text", ""), pictures)
    there = [update.get("content") for update in new if update.get("sessionUpdate") == "user_message_chunk"]  # Claude does repeat them
    messages = [(text.strip(), [each for each in pictures if each not in there]) for text, pictures in messages if pictures]

    result = []
    for update in new:
        result.append(update)
        if update.get("sessionUpdate") != "user_message_chunk":
            continue
        text = (update.get("content") or {}).get("text", "").strip()
        found = next((i for i, (said, _) in enumerate(messages) if said == text), None)
        if found is not None:
            result += [update | {"content": picture} for picture in messages[found][1]]
            del messages[: found + 1]
    return result


def read(name: str, cwd: str, folders: list[Path], tmp: Path | None = None) -> bytes:
    """
    A picture's file, if it is in one of the folders, wherever links lead. `tmp` is where the agent's /tmp is, if it has
    its own.
    """
    path = Path(os.path.normpath(Path(cwd) / (unquote(name.removeprefix("file://")) if name.startswith("file://") else name)))
    places = [(path, folders)]
    if tmp and path.is_relative_to("/tmp"):
        places.insert(0, (tmp / path.relative_to("/tmp"), [tmp]))
    allowed = False
    for place, within in places:
        real = place.resolve()
        if not any(real.is_relative_to(folder.resolve()) for folder in within):
            continue
        allowed = True
        try:
            # Not blocking, should it be a pipe.
            file = os.open(real, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
        except OSError:
            continue
        about = os.fstat(file)
        if not stat.S_ISREG(about.st_mode):
            os.close(file)
            continue
        with open(file, "rb") as opened:
            if about.st_size > MAX_FILE:
                raise NoPicture("The picture is too large.")
            return opened.read(MAX_FILE)
    raise NoPicture("The picture is no longer there." if allowed else "yondd may not show files from this folder.")


def prepare(data: bytes, height: int | None) -> tuple[str, bytes]:
    """Makes sure that it is a picture. With `height`, makes it small: that high at most, and three times as wide."""
    from PIL import Image, ImageOps  # only now: it takes memory, and many never need it

    try:
        with Image.open(io.BytesIO(data), formats=FORMATS) as image:
            if image.width * image.height > MAX_PIXELS:
                raise NoPicture("The picture is too large.")
            if height is None:
                return Image.MIME[image.format or ""], data
            height = max(16, min(height, MAX_HEIGHT))
            upright = ImageOps.exif_transpose(image)
            if upright.mode not in ("RGB", "RGBA"):
                upright = upright.convert("RGBA" if upright.has_transparency_data else "RGB")
            upright.thumbnail((3 * height, height))
            result = io.BytesIO()
            upright.save(result, "WEBP", quality=80)
            return "image/webp", result.getvalue()
    except NoPicture:
        raise
    except Exception as exc:  # whatever its decoders make of broken files
        raise NoPicture("This is not a picture that can be shown.") from exc
