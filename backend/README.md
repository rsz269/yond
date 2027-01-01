# yondd

Runs an [ACP](https://agentclientprotocol.com) coding agent and lets paired phones talk to it. For now the
agent is `agy acp`.

It adds what ACP over stdio lacks for use from a phone:

- **The agent stays up.** It is restarted when it exits or stops answering; conversations continue in the
  new process. A turn that was cut off is marked as interrupted, not repeated.
- **Turns do not need the phone.** They go on when it disconnects, and permission requests wait for it.
- **Everything is recorded** as numbered events, so a phone asks only for what it missed.
- **Only paired devices get in**, over TLS. Programs of the same user on the same computer need no pairing.

## Use

    uv run yondd run        # listens on port 7458, on all addresses
    uv run yondd pair       # shows a QR code and link for the phone
    uv run yondd devices
    uv run yondd revoke ID

`yondd.service` runs it as a systemd user service. Data is in `~/.local/share/yond`, or `$YOND_HOME`.

**A paired phone can make the agent run commands on this computer.** Pair only your own, and revoke lost ones.

## What the agent can use

`~/.config/yondd/config.toml` says so, and `yondd` does not start without it:

    root = "~/prj"                                 # the one folder in which it can work
    read_only = ["~/.cargo/bin", "~/.rustup"]      # programs and files it can use but not change
    docker = false                                 # true lets it do anything, as root
    pictures = ["~/Pictures"]                      # where else yondd may show pictures from; the agent gets nothing from it

The agent runs in [bubblewrap](https://github.com/containers/bubblewrap), as you and without root. Apart from the above it has:

- `/usr`, and of `/etc` what programs commonly need, read-only;
- a home folder of its own for caches, kept in `~/.local/share/yond/agent-home`, and a `/tmp` of its own, emptied when `yondd` starts;
- `~/.gemini`, where `agy` keeps its login and conversations; its settings and plugins there read-only, since an
  `agy` outside uses them too. `agy` cannot update itself from inside.

It does not have the rest of your home folder, `yondd`'s own data, other programs' processes, or sockets such as
Docker's, D-Bus's, the SSH agent's and X11's (the last needs Linux 6.12). `yondd` itself is outside, where the agent
cannot answer its own permission requests. With `_yond/accept_all` on, which is set for each session and off at first, nobody
looks at those: then this sandbox is all that limits the agent.

It still has the network, including services on this computer and your home network, everything in `root`, and all
of `agy`'s conversations. It can leave things in `root` that you run later, such as a git hook.

Sessions in other folders are not listed, and cannot be continued.
`--no-sandbox` turns all of this off.

## Sessions that are open in a terminal

They can be read but not written to, and what is said there shows when one opens the session or refreshes it. `agy`
keeps a session in memory and saves over what another `agy` has added, so two at once would lose messages. For the same
reason `yondd` gets such a session from a new `agy`, and restarts its own before going on with it. It recognizes them by
`agy`'s files: `presence/*.lock`, and the `steps` in `conversations/*.db`.

## Tests

    uv run pytest                                      # a fake agent, a few seconds
    YOND_LIVE=1 uv run pytest tests/test_live.py     # the real agy; uses a little quota

## Protocol

JSON-RPC 2.0 over one WebSocket (`wss://`), in both directions. Methods and data are ACP's where ACP has
them; our own start with `_yond/`.

**Pairing.** The link is `yond://pair?host=HOST:PORT&code=CODE&fp=FINGERPRINT`. The daemon's certificate is
self-signed: the client must check that its SHA-256 (of the DER form, in hex) equals `fp`, and nothing else
about it, on every connection. Connected without an `Authorization` header, a client can only call
`_yond/pair {code, name}`, which answers `{token, serverId, serverName}`; the connection is then ready for
use. Codes work once, within 5 minutes. Later connections send `Authorization: Bearer TOKEN`; a 401 (or close
code 4401) means the device is no longer paired.

**On the same computer**, programs of the same user can use the UNIX socket `yondd.sock` in the data folder
instead: the same protocol over plain `ws://`, with no pairing.

**Calls**

| Method | |
|---|---|
| `initialize` | Describes the daemon and agent. `_meta`: `serverId`, `serverName`, `agent: {ready, name, version}` |
| `session/list` | All sessions, also those started with `agy` elsewhere. `_meta`: `lastSeq`, `running`, `pendingPermissions`, `terminal` if it is open in an `agy` in a terminal, `agent` is the name of the agent that has it, `model` and `thinking` once known, and `folder`, which is `cwd` as seen from the folder the agent may use |
| `session/new {cwd}` | Answers like subscribe. The session starts in the mode `accept-edits`, if the agent has it: it edits files without asking, but still asks before commands. `cwd` can be relative to the folder the agent may use |
| `session/prompt {sessionId, prompt, messageId?}` | Answers `{stopReason, error?}` when the turn ends; an error answer means the prompt was not recorded. During a turn, steers it. `messageId`, chosen by the client, comes back in the recorded message. Sending one again does nothing if it had arrived, so after a disconnect clients just resend |
| `session/cancel {sessionId}` | |
| `_yond/session/options {sessionId}` | The model, thinking level and mode, with what there is to choose from: ACP's `configOptions`. Besides the agent's, `_yond/accept_all` is `on` if `yondd` allows by itself whatever the agent asks permission for, once each time. Questions with several ways to allow still go to the user |
| `session/set_config_option {sessionId, configId, value}` | Changes one, and answers with all of them. `yondd` sets it again whenever the agent has restarted |
| `_yond/session/subscribe {sessionId, after?}` | Streams events numbered above `after`, old and new. Answers `{session, modes, models, configOptions, reset}`. If `reset`, drop what you have cached: the stream starts from 1 |
| `_yond/session/unsubscribe {sessionId}` | |
| `_yond/session/refresh {sessionId}` | Looks whether the session has gone on in a terminal. Subscribing does so too |
| `_yond/usage {sessionId}` | What is left of the quota for the session's model: `limits: [{kind, remaining, resetsAt}]`, with `kind` `session` or `week`, `remaining` in percent and `resetsAt` if known. Comes from `agy`'s `/usage`, which uses none of it |
| `_yond/picture {sessionId, path or blob, height?}` | A picture as `{mimeType, data}`, with `data` in base64. `path` is one that the agent mentions, full or from the session's folder; it has to be in the agent's `root` or `/tmp`, in `agy`'s folder for this session, or in one of `pictures`. `blob` is one within the session. With `height`, a small version, that high at most and three times as wide |
| `_yond/session/delete {sessionId}` | Deletes the daemon's record and hides the session. `agy` keeps its own copy: ACP cannot delete it |
| `_yond/permission/answer {sessionId, requestId, optionId}` | The first answer counts |

**Notifications**

| Method | |
|---|---|
| `session/update {sessionId, update, _meta: {seq, ts}}` | An event of a subscribed session. Apart from ACP's own updates: `_yond/turn_ended {stopReason, error?}`, `_yond/permission_requested {requestId, toolCall, options}`, `_yond/permission_resolved {requestId, outcome}`, `_yond/history_replaced` (drop all events before this one). Diffs of existing files have only what has changed: one for each place, with `_meta: {oldLine, newLine}`. Pictures come without `data`, but with `_meta: {blob}`; see `_yond/picture` |
| `_yond/session/changed {session}`, `_yond/session/deleted {sessionId}` | For every session, subscribed or not |
| `_yond/agent {ready, ...}` | The agent went up or down |

**Errors** besides JSON-RPC's and the agent's own: -32002 not found, -32010 agent unavailable, -32011 not paired.

## Known limits

- A session's history is imported from `agy` once. What is later added to it from a terminal is known to the
  agent but does not show up here.
- One agent process serves all sessions, so a crash interrupts every running turn.
