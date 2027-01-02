import shutil
import subprocess
from pathlib import Path

import pytest

import yondd

SCRIPTS = sorted((Path(yondd.__file__).parent / "web").glob("*.js"))


@pytest.mark.skipif(not shutil.which("node"), reason="needs Node.js")
@pytest.mark.parametrize("script", SCRIPTS, ids=lambda s: s.name)
def test_scripts_parse(script):
    """A syntax error in any of them leaves the page at "Connecting…"."""
    check = subprocess.run(["node", "--input-type=module", "--check"], input=script.read_bytes(), capture_output=True)
    assert check.returncode == 0, check.stderr.decode()
