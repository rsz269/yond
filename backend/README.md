# yondd

Runs [ACP](https://agentclientprotocol.com) coding agents and lets paired phones talk to them: `agy acp`, and Claude
Code if it is [set up](#claude).

It adds what ACP over stdio lacks for use from a phone:

- **Updates do not disturb agents.** `systemctl --user reload yondd` puts the installed version in the place of the
  running one, in the same process, and the agents go on with what they do. `restart` waits until they are done.
- **The agent stays up.** It is restarted when it exits or stops answering; conversations continue in the
  new process. A turn that was cut off is marked as interrupted, not repeated.
- **Turns do not need the phone.** They go on when it disconnects, and permission requests wait for it.
- **Everything is recorded** as numbered events, so a phone asks only for what it missed.
- **Only paired devices get in**, over TLS. Programs of the same user on the same computer need no pairing.

## Use

    uv run yondd run        # listens on port 7458 (TLS), and 7459 for the web client
    uv run yondd pair       # shows a QR code and link for the phone
    uv run yondd web        # shows a link that opens the web client in a browser on this computer
    uv run yondd devices
    uv run yondd revoke ID

Pass `--web-port PORT` to pick another localhost port for the web client, `--no-web` to disable it, or `--web-dir DIR`
while developing the frontend.

**The web client** only works on this computer. That includes the agents, which share its network, so a browser has to sign
in with the link from `yondd web`, once; `yondd devices` lists it and `yondd revoke` signs it out. The page keeps
its token in `localStorage` and not in a cookie, since browsers also send those to servers on other ports, such as one that an
agent runs. It is at `127.0.0.1` only, not at `localhost`. `yondd` keeps the port while it is replaced, so no agent can
take its place.

`yondd.service` runs it as a systemd user service. Data is in `~/.local/share/yond`, or `$YOND_HOME`.

**A paired phone can make the agent run commands on this computer.** Pair only your own, and revoke lost ones.

## Claude

Claude Code does not speak ACP, so this needs [claude-agent-acp](https://github.com/agentclientprotocol/claude-agent-acp),
which runs the `claude` you have installed, and Node.js 22:

    mkdir -p ~/.local/opt/claude-agent-acp && cd ~/.local/opt/claude-agent-acp
    npm install --omit=optional @agentclientprotocol/claude-agent-acp@0.120.1

Then add to `config.toml`, with Node.js among `read_only` if it is in your home folder:

    claude = "~/.local/opt/claude-agent-acp"

Apply that with `systemctl --user reload yondd`, and sign in once:

    yondd login

- **It has a login of its own**, apart from that of the `claude` in your terminals. Claude Code renews its login under
  locks that do not reach into the sandbox, so with a shared one both could end up logged out. Use counts towards your
  plan as usual. Check [Anthropic's terms](https://code.claude.com/docs/en/legal-and-compliance) before you offer this to others.
- **It runs only while it is used**, and stops after five minutes without. Commands that it has left running in the
  background end then too. With one conversation open it takes about 300 MB.
- **Conversations are shared** with the `claude` in your terminals, in `~/.claude/projects`: those from the folder that
  the agents may use. Claude Code deletes old ones after a while; what `yondd` has of them stays.
- **Your settings apply**, such as `CLAUDE.md`, skills and hooks, but hooks fail if they run programs that the sandbox
  does not have. Only the mode is ours: it edits without asking but asks before commands, unless you choose otherwise.
  MCP servers that you have added for yourself are missing, since they are kept in `~/.claude.json`.

## What the agents can use

`~/.config/yondd/config.toml` says so, and `yondd` does not start without it:

    root = "~/prj"                                 # the one folder in which it can work
    read_only = ["~/.cargo/bin", "~/.rustup"]      # programs and files it can use but not change
    docker = false                                 # true lets it do anything, as root
    pictures = ["~/Pictures"]                      # where else yondd may show pictures from; the agent gets nothing from it

Each agent runs in [bubblewrap](https://github.com/containers/bubblewrap), as you and without root. Apart from the above it has:

- `/usr`, and of `/etc` what programs commonly need, read-only;
- a home folder of its own for caches, kept in `~/.local/share/yond/agent-home*`, and a `/tmp` of its own, emptied when `yondd` starts;
- `~/.gemini`, where `agy` keeps its login and conversations; its settings and plugins there read-only, since an
  `agy` outside uses them too. `agy` cannot update itself from inside. Only `agy` gets these;
- Claude instead gets `~/.claude/projects`, without the conversations from other folders, and your settings in
  `~/.claude` read-only. Conversations that you start in other folders while it runs are visible to it until it stops.

It does not have the rest of your home folder, `yondd`'s own data, other programs' processes, or sockets such as
Docker's, D-Bus's, the SSH agent's and X11's (the last needs Linux 6.12). `yondd` itself is outside, where the agent
cannot answer its own permission requests. With `_yond/accept_all` on, which is set for each session and off at first, nobody
looks at those: then this sandbox is all that limits the agent.

It still has the network, including services on this computer and your home network, everything in `root`, and all
of `agy`'s conversations. It can leave things in `root` that you run later, such as a git hook,
or hooks in a project's `.claude/settings.json`.

Sessions in other folders are not listed, and cannot be continued.
`--no-sandbox` turns all of this off.

## Cloud machines

Agents can start Google Cloud machines, for example to measure on another processor, if the configuration says which:

    [machines]
    project = "my-project"
    ssh_agent = "/run/user/1000/yond-ssh/agent.sock"  # one that the agents can use: its folder has to be in `read_only`
    hours = 3                                         # unless the agent says otherwise
    max_hours = 8
    allow_project_images = false                      # true also lets agents pick any custom image/family in `project`

    [machines.types.intel]
    machine = "c4-standard-16"
    zone = "europe-west4-a"
    about = "Intel Emerald Rapids"                    # for the agent; optional, as are image, image_project, disk (GB) and disk_type

    [machines.images.cuda]                            # optional named image presets (exact `image` or `image_family`)
    image = "cuda-12-4-ubuntu-2404"                   # or: image_family = "cuda-ubuntu"
    image_project = "my-project"                      # optional; defaults to `machines.project`
    disk = 100                                        # optional minimum boot disk size in GB
    about = "Ubuntu 24.04 with CUDA 12.4"

    [machines.folders.my-gpu-project]                 # optional per-folder overrides (relative to `root` or full path)
    allow_project_images = true                       # can also override `hours`, `max_hours`, `types`, and `images`

`yondd` runs `gcloud` with your login, which the agents do not get. They get MCP tools from it: `list_machine_types`,
`start_machine`, `machine_status` and `delete_machine`. Conversations opened from then on have them.

- You are asked about each machine, by `yondd` itself: "accept all tool calls" does not count here.
- There is one machine at a time, and only the conversation that started it can use or delete it.
- Google deletes it after the agreed time, even if this computer is off. That cannot be extended. `yondd` deletes
  it when the agent is done, when its time is up or when its conversation is deleted, and looks for forgotten ones.
- It has no access to your Google account. The agent logs in as `agent` and may use `sudo` there. The key is made for
  that one machine, and stays in the SSH agent: no agent can read it.

`yondd machines` lists them, and `yondd machines --delete` deletes them all. Only those with the label `yond-machine` count.

## Sessions that are open in a terminal

They can be read but not written to, and what is said there shows when one opens the session or refreshes it. `agy`
keeps a session in memory and saves over what another `agy` has added, so two at once would lose messages. For the same
reason `yondd` gets such a session from a new `agy`, and restarts its own before going on with it. It recognizes them by
`agy`'s files: `presence/*.lock`, and the `steps` in `conversations/*.db`.

Claude Code looks anew whenever it opens a session, so there nothing has to restart. `yondd` only reads a session until
somebody writes to it, since merely opening one adds to its file. When one has gone on, it reads only the
end, if that fits what it has. It recognizes them by `~/.claude/sessions/*.json`.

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
| `initialize` | Describes the daemon and agent. `_meta`: `serverId`, `serverName`, `agent: {ready, name, version}` is the first agent, and `agents: [{id, name}]` are all |
| `_yond/folders` | Where a session can take place: `folders: [{cwd, folder}]`, the folder that the agents may use and those in it. Empty without a sandbox |
| `session/list` | All sessions, also those started elsewhere. `_meta`: `lastSeq`, `running`, `pendingPermissions`, `pendingMessages` (message ids of open turns, when any), `terminal` if it is open in a terminal, `agent` is the name of the agent that has it, `model` and `thinking` once known, and `folder`, which is `cwd` as seen from the folder the agent may use |
| `session/new {cwd, agent?}` | Answers like subscribe. `agent` is an id from `initialize`; without, it is the first. The session starts in the mode `accept-edits` (`acceptEdits` with Claude), if the agent has it: it edits files without asking, but still asks before commands. `cwd` can be relative to the folder the agent may use |
| `session/prompt {sessionId, prompt, messageId?}` | Answers `{stopReason, error?}` when the turn ends; an error answer means the prompt was not recorded. During a turn, steers it. `messageId`, chosen by the client, comes back in the recorded message. Sending one again does nothing if it had arrived, so after a disconnect clients just resend |
| `session/cancel {sessionId}` | |
| `_yond/session/options {sessionId}` | The model, thinking level and mode, with what there is to choose from: ACP's `configOptions`. Besides the agent's, `_yond/accept_all` is `on` if `yondd` allows by itself whatever the agent asks permission for, once each time. Questions with several ways to allow still go to the user |
| `session/set_config_option {sessionId, configId, value}` | Changes one, and answers with all of them. `yondd` sets it again whenever the agent has restarted |
| `_yond/session/subscribe {sessionId, after?, atOnce?}` | Streams events numbered above `after`, old and new. Answers `{session, modes, models, configOptions, reset}`. If `reset`, drop what you have cached: the stream starts from 1. First looks whether the conversation has gone on elsewhere, which can take seconds for a long one; with `atOnce: true`, that happens afterwards, with `_meta.updating` in the session until it is done |
| `_yond/session/unsubscribe {sessionId}` | |
| `_yond/session/refresh {sessionId}` | Looks whether the session has gone on in a terminal. Subscribing does so too |
| `_yond/usage {sessionId}` | What is left of the quota for the session's model: `limits: [{kind, remaining, resetsAt}]`, with `kind` `session` or `week`, `remaining` in percent and `resetsAt` if known. Comes from `agy`'s `/usage`, which uses none of it. Claude's are as of the last time a session of its was open |
| `_yond/picture {sessionId, path or blob, height?}` | A picture as `{mimeType, data}`, with `data` in base64. `path` is one that the agent mentions, full or from the session's folder; it has to be in the agent's `root` or `/tmp`, in `agy`'s folder for this session, or in one of `pictures`. `blob` is one within the session. With `height`, a small version, that high at most and three times as wide |
| `_yond/session/rename {sessionId, title}` | Gives the session a title of the user's own, which the agent does not overwrite; answers `{session}` |
| `_yond/session/delete {sessionId}` | Deletes the daemon's record and hides the session. `agy` keeps its own copy: ACP cannot delete it |
| `_yond/permission/answer {sessionId, requestId, optionId}` | The first answer counts |

**Notifications**

| Method | |
|---|---|
| `session/update {sessionId, update, _meta: {seq, ts}}` | An event of a subscribed session. Apart from ACP's own updates: `_yond/turn_ended {stopReason, messageId?, error?}`, `_yond/permission_requested {requestId, toolCall, options}`, `_yond/permission_resolved {requestId, outcome}`, `_yond/history_replaced` (drop all events before this one). Diffs of existing files have only what has changed: one for each place, with `_meta: {oldLine, newLine}`. Pictures come without `data`, but with `_meta: {blob}`; see `_yond/picture` |
| `_yond/session/changed {session}`, `_yond/session/deleted {sessionId}` | For every session, subscribed or not |
| `_yond/agent {ready, ...}` | The agent went up or down |

**Errors** besides JSON-RPC's and the agent's own: -32002 not found, -32010 agent unavailable, -32011 not paired.

## Known limits

- One process of an agent serves all its sessions, so a crash interrupts every running turn.
- Of the pictures in a session from elsewhere, only the latest 64 MB are kept.
