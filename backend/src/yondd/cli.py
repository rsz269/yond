import argparse
import asyncio
import fcntl
import logging
import os
import shlex
import signal
import socket
import subprocess
import sys
from pathlib import Path
from urllib.parse import urlencode

import segno

from . import claude, handover, machines, tls
from .agents import Profile, agy, claude_code
from .hub import Hub, spawn
from .sandbox import ConfigError, Sandbox
from .server import start_local_server, start_server
from .store import Store
from .web import RunningWebServer, start_web_server

DEFAULT_PORT = 7458
DEFAULT_WEB_PORT = 7459
log = logging.getLogger("yondd")


def home() -> Path:
    path = Path(os.environ.get("YOND_HOME") or Path.home() / ".local/share/yond")
    path.mkdir(parents=True, exist_ok=True, mode=0o700)
    return path


def config_file() -> Path:
    return Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "yondd/config.toml"


def open_store() -> Store:
    path = home() / "yondd.db"
    path.touch(mode=0o600)
    return Store(path)


def lan_address() -> str:
    """This computer's address on the network it reaches others through. Sends nothing."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        try:
            probe.connect(("192.0.2.1", 9))
            return probe.getsockname()[0]
        except OSError:
            return "127.0.0.1"


def pairing_link(address: str, port: int, code: str, fingerprint: str) -> str:
    if ":" in address:
        address = f"[{address}]"  # IPv6
    return "yond://pair?" + urlencode({"host": f"{address}:{port}", "code": code, "fp": fingerprint}, safe=":")


def prepare(args) -> tuple[Sandbox | None, list[Profile]]:
    """Fails with a ConfigError if the agents could not run."""
    sandbox = None
    if not args.no_sandbox:
        sandbox = Sandbox.load(config_file(), home())
        sandbox.check()
        if sandbox.machines:
            machines.Config.parse(dict(sandbox.machines))
    profiles = [agy(shlex.split(args.agent))]
    if sandbox and sandbox.claude:
        claude.find_program()  # or it would only show when somebody wants to use it
        profiles.append(claude_code(sandbox.claude))
    return sandbox, profiles


def check(args) -> None:
    """For the yondd that runs, before it lets this one take its place."""
    if config_file().exists():
        prepare(argparse.Namespace(no_sandbox=False, agent="agy acp"))
    print(handover.VERSION)


async def serve(args) -> None:
    # A second daemon would think that the first one's turns were cut off.
    lock = open(home() / "yondd.lock", "w")  # noqa: SIM115, ASYNC230 - until we exit
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        raise SystemExit("yondd is running already.") from None
    before = handover.received()
    sandbox, profiles = prepare(args)
    if not sandbox:
        log.warning("the agent runs without a sandbox, and can use all that you can")
    else:
        if not before:
            sandbox.clear_tmp()
        log.info("the agents may use %s", sandbox.root)
    store = open_store()
    context = tls.server_context(*tls.ensure_certificate(home()))
    hub = Hub(store, profiles, sandbox=sandbox, before=before)
    server = await start_server(hub, args.host, args.port, context)
    local = await start_local_server(hub, home() / "yondd.sock")  # after the port, which a second daemon fails to get
    port = server.sockets[0].getsockname()[1]
    store.set_meta("port", str(port))
    web = None
    if not args.no_web:
        web_port = args.web_port if args.web_port is not None else (0 if args.port == 0 else DEFAULT_WEB_PORT)
        static_dir = Path(args.web_dir) if args.web_dir else None
        try:
            web = await start_web_server(hub, web_port, static_dir=static_dir, listening=(before or {}).get("web"))
        except OSError as exc:  # no reason to end the agents
            log.error("no web client: %s", exc)
    if web:
        web_port = web.sockets[0].getsockname()[1]
        log.info("web client on port %d; open it with `yondd web`", web_port)
    store.set_meta("web_port", str(web_port) if web else "")
    log.info("listening on %s:%d; pair a phone with `yondd pair`", args.host, port)
    running = asyncio.create_task(hub.run())
    loop, tasks = asyncio.get_running_loop(), set()
    loop.add_signal_handler(signal.SIGINT, running.cancel)
    loop.add_signal_handler(signal.SIGTERM, lambda: spawn(tasks, stop_gently(hub, running)))
    loop.add_signal_handler(signal.SIGHUP, lambda: spawn(tasks, replace(hub, running, web)) if not tasks else None)
    try:
        await running
    except asyncio.CancelledError:
        log.info("stopping")
    finally:
        for listening in filter(None, (web, server, local)):
            listening.close()
            await listening.wait_closed()


def login(args) -> None:
    sandbox = Sandbox.load(config_file(), home())
    if not sandbox.claude:
        raise ConfigError(f"Say in {config_file()} where claude-agent-acp is: claude = FOLDER")
    given = claude.home()
    raise SystemExit(subprocess.run(sandbox.command([str(given.programs[0]), "auth", "login"], given)).returncode)


async def stop_gently(hub: Hub, running: asyncio.Task) -> None:
    if hub.is_working and await handover.is_restarting():
        log.info("restarting once the agents are done; `systemctl --user reload yondd` would not have to wait")
        while hub.is_working:
            await asyncio.sleep(0.2)
    running.cancel()


async def replace(hub: Hub, running: asyncio.Task, web: RunningWebServer | None) -> None:
    """Lets the installed yondd go on in our place."""
    if (version := await handover.check()) is None:
        return
    if version != handover.VERSION:
        log.info("the installed yondd cannot take over running agents; waiting until they are done")
        while hub.is_working:
            await asyncio.sleep(0.2)
        running.cancel()
        await asyncio.gather(running, return_exceptions=True)
        return
    log.info("handing over to the installed yondd")
    while (state := hub.hand_over()) is None:
        await asyncio.sleep(0.02)
    handover.replace(state | ({"web": web.sockets[0].fileno()} if web else {}))


def pair(args) -> None:
    store = open_store()
    port = int(store.get_meta("port") or DEFAULT_PORT)
    try:
        socket.create_connection(("127.0.0.1", port), timeout=1).close()
    except OSError:
        print(f"Note: nothing is listening on port {port}; start the daemon with `yondd run`.\n")
    cert, _ = tls.ensure_certificate(home())
    link = pairing_link(args.address or lan_address(), port, store.create_pairing_code(), tls.fingerprint(cert))
    segno.make(link, error="l").terminal(compact=True)
    print(f"\n{link}\n\nScan the code with the phone, or paste the link into the app. It works once, within 5 minutes.")


def web_link(args) -> None:
    store = open_store()
    if not (port := store.get_meta("web_port")):
        raise SystemExit("yondd runs without the web client, or not at all.")
    try:
        socket.create_connection(("127.0.0.1", int(port)), timeout=1).close()
    except OSError:
        raise SystemExit("yondd is not running.") from None
    print(f"http://127.0.0.1:{port}/#code={store.create_pairing_code()}\n\nOpen this in a browser on this computer. It works once, within 5 minutes.")


def show_machines(args) -> None:
    given = Sandbox.load(config_file(), home()).machines
    if not given:
        raise ConfigError(f"There is no [machines] in {config_file()}; see backend/README.md")
    machines.show(machines.Config.parse(dict(given)), args.delete)


def devices(args) -> None:
    for device in open_store().devices():
        print(f"{device['id']}  {device['name']}  paired {device['created_at']}, last connected {device['last_seen'] or 'never'}")


def revoke(args) -> None:
    if not open_store().revoke(args.device):
        raise SystemExit("No such device; see `yondd devices`.")


def main() -> None:
    parser = argparse.ArgumentParser(prog="yondd", description="Keeps a coding agent running and lets paired phones talk to it.")
    commands = parser.add_subparsers(required=True)

    command = commands.add_parser("run", help="run the daemon")
    command.add_argument("--host", default="0.0.0.0", help="address to listen on (default: all)")
    command.add_argument("--port", type=int, default=DEFAULT_PORT)
    command.add_argument("--web-port", type=int, default=None, help=f"localhost HTTP port for the web client (default: {DEFAULT_WEB_PORT})")
    command.add_argument("--web-dir", default=None, help="serve the web client from this folder instead of the installed copy")
    command.add_argument("--no-web", action="store_true", help="do not start the localhost web client")
    command.add_argument("--agent", default="agy acp", help="the ACP agent's command line (default: %(default)s)")
    command.add_argument("--no-sandbox", action="store_true", help="let the agent use all that you can, whatever the configuration says")
    command.add_argument("--verbose", action="store_true")
    command.set_defaults(run=lambda args: asyncio.run(serve(args)))

    command = commands.add_parser("check", help="see whether the configuration works, without starting anything")
    command.set_defaults(run=check)

    command = commands.add_parser("login", help="sign in to Claude, for the one that yondd runs; those in your terminals have another login")
    command.set_defaults(run=login)

    command = commands.add_parser("pair", help="create a link that pairs a phone")
    command.add_argument("--address", help="this computer's address as the phone sees it (default: its LAN address)")
    command.set_defaults(run=pair)

    command = commands.add_parser("web", help="create a link that signs a browser on this computer in to the web client")
    command.set_defaults(run=web_link)

    command = commands.add_parser("machines", help="list the cloud machines that the agents have started")
    command.add_argument("--delete", action="store_true", help="delete them all")
    command.set_defaults(run=show_machines)

    command = commands.add_parser("devices", help="list paired devices, and browsers")
    command.set_defaults(run=devices)

    command = commands.add_parser("revoke", help="unpair a device, disconnecting it")
    command.add_argument("device", help="its id")
    command.set_defaults(run=revoke)

    args = parser.parse_args()
    logging.basicConfig(level=logging.DEBUG if getattr(args, "verbose", False) else logging.INFO, format="%(levelname)s %(name)s: %(message)s")
    logging.getLogger("websockets").setLevel(logging.WARNING)
    try:
        args.run(args)
    except ConfigError as exc:
        print(exc, file=sys.stderr)
        raise SystemExit(os.EX_CONFIG) from None  # so that systemd does not try again


if __name__ == "__main__":
    main()
