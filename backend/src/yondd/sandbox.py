"""
What the agent may use of this computer: one folder of the user's, and what it needs to run.

The agent runs in bubblewrap (`bwrap`), which needs no root. The daemon itself stays outside: it decides what the
agent may do and holds the devices' pairings, so the agent must not be able to reach into it.
"""

import ctypes
import logging
import os
import shutil
import subprocess
import tomllib
from dataclasses import dataclass
from pathlib import Path

log = logging.getLogger("yondd.sandbox")

EXAMPLE = """\
# The folder in which the agent may work. It sees nothing else of your home folder.
root = "~/projects"

# Programs and files it may use besides, but not change.
read_only = ["~/.gitconfig"]
"""

# Of /etc, what programs commonly need.
ETC = (
    "alternatives ca-certificates fonts gai.conf gitconfig group host.conf hosts ld.so.cache ld.so.conf ld.so.conf.d localtime mime.types "
    "nsswitch.conf passwd perl protocols resolv.conf services ssl timezone"
).split()

# agy keeps its login and conversations here, for all that run it...
AGENT_STATE = [".gemini"]
# ...but also what it runs or obeys. An agy outside the sandbox must not get that from one inside.
AGENT_SETTINGS = [
    f".gemini/{name}"
    for name in ("config", *(f"antigravity-cli/{name}" for name in ("settings.json", "bin", "builtin", "plugins", "skills", "plugin_cli_shims")))
]


class ConfigError(Exception):
    pass


@dataclass(frozen=True)
class Sandbox:
    root: Path
    private: Path  # the home folder that the agent sees, for caches and the like
    read_only: tuple[Path, ...] = ()
    docker: bool = False
    pictures: tuple[Path, ...] = ()  # where else the daemon may show pictures from; the agent gets nothing from it

    @classmethod
    def load(cls, file: Path, data: Path) -> Sandbox:
        """Reads the configuration. `data` is the daemon's own folder."""
        try:
            config = tomllib.loads(file.read_text())
        except FileNotFoundError:
            raise ConfigError(f"Say in {file} which folder the agent may use. For example:\n\n{EXAMPLE}") from None
        except (OSError, ValueError) as exc:
            raise ConfigError(f"{file}: {exc}") from None
        if unknown := config.keys() - {"root", "read_only", "docker", "pictures"}:
            raise ConfigError(f"{file}: unknown setting: {', '.join(sorted(unknown))}")
        root, docker = config.get("root"), config.get("docker", False)
        read_only, pictures = config.get("read_only", []), config.get("pictures", [])
        lists = isinstance(read_only, list) and isinstance(pictures, list) and all(isinstance(path, str) for path in (*read_only, *pictures))
        if not isinstance(root, str) or not isinstance(docker, bool) or not lists:
            raise ConfigError(f"{file}: `root` has to be a folder, `read_only` and `pictures` a list of them, and `docker` true or false")

        home = Path.home()
        secrets = [data, file.parent]
        paths = []
        for name in (root, *read_only, *pictures):
            path = Path(os.path.normpath(Path(name).expanduser()))
            if not path.is_absolute():
                raise ConfigError(f"{file}: {name} has to start with / or ~/")
            if not path.exists():
                raise ConfigError(f"{file}: {name} does not exist")
            if any(_overlap(path, secret) for secret in secrets):
                raise ConfigError(f"{file}: {name} would give access to yondd's own files")
            paths.append(path)
        if not paths[0].is_dir() or home.is_relative_to(paths[0]) or any(_overlap(paths[0], home / state) for state in AGENT_STATE):
            raise ConfigError(f"{file}: `root` has to be a folder within your home folder or elsewhere, such as ~/projects")
        shown = len(paths) - len(pictures)
        return cls(paths[0], data / "agent-home", tuple(paths[1:shown]), docker, tuple(paths[shown:]))

    @property
    def tmp(self) -> Path:
        """What the agent sees as /tmp. Outside, so that we can show the pictures it leaves there."""
        return self.private.with_name("agent-tmp")

    def clear_tmp(self) -> None:
        """For when no agent runs."""
        shutil.rmtree(self.tmp, ignore_errors=True)

    def allows(self, cwd: str) -> bool:
        """Whether the agent can work in this folder."""
        path, root = Path(os.path.normpath(cwd)), self.root.resolve()
        return (path.is_relative_to(self.root) or path.is_relative_to(root)) and path.resolve().is_relative_to(root)

    def name(self, cwd: str) -> str:
        """An allowed folder, as seen from the root, which is ''."""
        name = str(Path(cwd).resolve().relative_to(self.root.resolve()))
        return "" if name == "." else name

    def command(self, agent: list[str]) -> list[str]:
        """The command line that runs `agent` inside."""
        bwrap = shutil.which("bwrap")
        if not bwrap:
            raise ConfigError("The agent's sandbox needs bubblewrap. Install it: sudo apt install bubblewrap")
        program = shutil.which(agent[0])
        if not program:
            raise ConfigError(f"There is no {agent[0]}")
        home = Path.home()
        for folder in (self.private, self.tmp):
            folder.mkdir(parents=True, exist_ok=True, mode=0o700)

        args = [bwrap, "--unshare-user", "--unshare-pid", "--unshare-ipc", "--unshare-uts", "--unshare-cgroup-try", "--die-with-parent"]
        args += ["--ro-bind", "/usr", "/usr"]
        for name in ("bin", "sbin", "lib", "lib32", "lib64"):
            source = Path("/", name)
            if source.is_symlink():
                args += ["--symlink", os.readlink(source), str(source)]
            elif source.exists():
                args += ["--ro-bind", str(source), str(source)]
        for source in [Path("/etc", name) for name in ETC] + sorted(Path("/etc").glob("java*")):
            args += ["--ro-bind-try", str(source), str(source)]
        args += ["--proc", "/proc", "--dev", "/dev", "--bind", str(self.tmp), "/tmp", "--tmpfs", "/var/tmp", "--dir", "/run"]

        args += ["--bind", str(self.private), str(home)]
        for state in AGENT_STATE:
            args += ["--bind-try", str(home / state), str(home / state)]
        for settings in AGENT_SETTINGS:
            args += ["--ro-bind-try", str(home / settings), str(home / settings)]
        args += _at_both_names("--bind", self.root)
        for path in (*self.read_only, Path(program)):
            args += _at_both_names("--ro-bind", path)
        if self.docker:
            args += ["--bind", "/run/docker.sock", "/run/docker.sock", "--symlink", "/run", "/var/run"]

        # Not our environment: it may hold secrets, and names sockets.
        args += ["--clearenv"]
        environment = {"HOME": str(home), "PATH": self._path(program), "SHELL": "/bin/bash", "TERM": "xterm-256color", "LANG": "C.UTF-8"}
        environment |= {name: value for name, value in os.environ.items() if name in ("USER", "LOGNAME", "LANG", "TZ") or name.startswith("LC_")}
        for name, value in environment.items():
            args += ["--setenv", name, value]
        return [*args, "--chdir", str(self.root), "--", program, *agent[1:]]

    def _path(self, program: str) -> str:
        """With the folders of the programs it may use."""
        folders = [str(Path(program).parent)]
        for path in self.read_only:
            if path.is_file():
                if os.access(path, os.X_OK):
                    folders.append(str(path.parent))
            elif (path / "bin").is_dir():
                folders.append(str(path / "bin"))
            elif path.name == "bin":
                folders.append(str(path))
        return ":".join(dict.fromkeys([*folders, "/usr/local/bin", "/usr/bin", "/bin", "/usr/sbin", "/sbin"]))

    def check(self) -> None:
        """Makes sure that it works here, so that the agent never runs without."""
        try:
            done = subprocess.run(self.command(["true"]), preexec_fn=scope_sockets, capture_output=True, text=True, timeout=10)
        except (OSError, subprocess.SubprocessError) as exc:
            raise ConfigError(f"The agent's sandbox does not work: {exc}") from None
        if done.returncode:
            raise ConfigError(f"The agent's sandbox does not work: {done.stderr.strip()}")
        if landlock_version() < 6:
            log.warning("this kernel cannot keep the agent from sockets without a file, such as X11's; Linux 6.12 or later can")
        if (code := Path(__file__).resolve()).is_relative_to(self.root.resolve()):
            log.warning("yondd itself is in the agent's folder (%s), so the agent could change it; install it with `uv tool install`", code.parent)


def _overlap(a: Path, b: Path) -> bool:
    """Whether one is the other or within it, whatever links lead there."""
    a, b = a.resolve(), b.resolve()
    return a.is_relative_to(b) or b.is_relative_to(a)


def _at_both_names(how: str, path: Path) -> list[str]:
    """Links may lead somewhere that does not exist inside."""
    return [part for name in dict.fromkeys((path, path.resolve())) for part in (how, str(name), str(name))]


# Landlock, for the sockets that have no file which one could hide

_libc = ctypes.CDLL(None, use_errno=True)
_CREATE_RULESET, _RESTRICT_SELF, _NO_NEW_PRIVS = 444, 446, 38
_rules = (ctypes.c_uint64 * 3)(0, 0, 1)  # no files, no ports, LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET


def landlock_version() -> int:
    return _libc.syscall(_CREATE_RULESET, None, 0, 1)


def scope_sockets() -> None:
    """Keeps this process and its children from others' abstract sockets, for good. For use between fork and exec."""
    if landlock_version() < 6:
        return
    ruleset = _libc.syscall(_CREATE_RULESET, ctypes.byref(_rules), ctypes.sizeof(_rules), 0)
    if ruleset < 0 or _libc.prctl(_NO_NEW_PRIVS, 1, 0, 0, 0) or _libc.syscall(_RESTRICT_SELF, ruleset, 0):
        raise OSError(ctypes.get_errno(), "Landlock failed")
    os.close(ruleset)
