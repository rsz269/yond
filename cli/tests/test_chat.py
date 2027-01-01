"""Conversations in the terminal. See test_yond.py for how to run this."""

import signal

from conftest import Setup

READY = "ctrl-d to leave"


def test_a_conversation(setup, term):
    chat = term(setup)
    chat.until(READY)
    assert "No conversations" in setup.yond("list") or str(setup.project) not in setup.yond("list", "--all")  # nothing yet
    chat.type("hellö\x1b[D\x1b[Dl\r")
    chat.until("you said helllö")
    chat.until(lambda text: READY in text and "A title" in text)
    chat.type("one\ntwo\r")  # ctrl-j
    text = chat.until("you said one")
    left = chat.leave()
    assert left.count("> helllö") == 1 and left.count("you said helllö") == 1  # nothing is left of earlier drawing
    assert "> one\n  two\n\nyou said one\ntwo" in left
    assert READY not in left and text

    id = left.split("yond open ")[1].split()[0]
    line = next(line for line in setup.yond("list").splitlines() if id in line)
    assert "now" in line and str(setup.project) in line and "A title" in line
    for args in (["open", id], ["-c"], ["open", id[:2]]):
        again = term(setup, *args)
        again.until(READY)
        again.until("> one\n  two\n\nyou said one\ntwo")
        again.leave()


def test_work_with_permission(setup, term):
    chat = term(setup)
    chat.until(READY)
    chat.type("work\r")
    text = chat.until("1 Allow   2 Deny")
    assert "? cat a.txt" in text and "▸ Look" in text and "· Change" in text and "press 1 or 2" in text
    chat.type("\x1b[200~1\x1b[201~")  # a paste is no answer
    chat.until("› 1")
    chat.type("\x7f1")
    chat.until("All done.")
    text = chat.until(READY)
    assert text[text.index("> work"):text.index("All done.")] == (
        "> work\n\n  Hmm.\n\n● cat a.txt\n  one\n  two\n\n✓ Allow: cat a.txt\n\n● Edit /p/a.txt +1 -1\n  1   one\n  2 - two\n  2 + 2\n\n"
    )
    assert "Look" not in text  # the to-do list goes when the work is done


def test_two_terminals(setup, term):
    first = term(setup)
    first.until(READY)
    first.type("hello\r")
    first.until("you said hello")
    second = term(setup, "-c")
    second.until("you said hello")
    second.type("ask\r")
    first.until("> ask")
    first.until("1 Allow   2 Reject")
    second.until("1 Allow   2 Reject")
    first.type("2")
    for each in (first, second):
        each.until("✗ Reject: rm")
        each.until('"optionId": "no"')
        each.until(lambda text: "1 Allow" not in text)


def test_stopping(setup, term):
    chat = term(setup)
    chat.until(READY)
    chat.type("wait\r")
    chat.until("waiting")
    chat.until("esc to stop")
    chat.type("\x1b")
    chat.until("Stopped.")
    chat.until(READY)
    chat.type("fail\r")
    chat.until("The agent stopped: quota exceeded")


def test_a_narrower_window(setup, term):
    chat = term(setup, width=70)
    chat.until(READY)
    chat.type("wait\r")
    chat.until("esc to stop")
    chat.type("x" * 60)
    chat.until("x" * 60)
    chat.resize(40, 24)
    chat.pump(0.5)
    chat.type("y")
    chat.until("xy")
    chat.type("\x1b")
    chat.until("Stopped.")


def test_a_long_conversation(setup, term):
    chat = term(setup, height=10)
    chat.until(READY)
    text = "\n".join(f"line {i}" for i in range(1500))
    chat.type(f"\x1b[200~{text}\x1b[201~\r")
    chat.until("you said line 0")
    chat.until(lambda text: text.count("line 1499") == 2)
    again = term(setup, "-c")
    again.until("earlier lines")
    again.until("line 1499")


def test_new_in_another_folder(setup, term, tmp_path):
    (tmp_path / "other").mkdir()
    chat = term(setup, "new", "../other")
    chat.until(str(tmp_path / "other")[:20])
    chat.type("hello\r")
    chat.until("you said hello")
    assert str(tmp_path / "other") in setup.yond("list")
    assert "no conversation in this folder" in "".join(term(setup, "-c").until("no conversation in this folder"))
    assert "No such file" in term(setup, "new", "nowhere").until("No such file")


def test_the_daemon_goes_away(tmp_path, term):
    setup = Setup(tmp_path)
    setup.start()
    try:
        chat = term(setup)
        chat.until(READY)
        chat.type("wait\r")
        chat.until("waiting")
        setup.stop(signal.SIGKILL)
        chat.until("offline")
        chat.type("hello again\r")
        chat.until("> hello again")
        setup.start()
        text = chat.until("you said hello again")
        assert "The agent was interrupted" in text
        chat.until(READY)
        assert chat.leave().count("> hello again") == 1
    finally:
        setup.stop()
