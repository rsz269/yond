# yond

Talk to a coding agent on your computer from your phone or terminal.

- **[backend/](backend/README.md)**, a small Python daemon. It keeps the agent (`agy acp`) running, records
  its conversations, and serves them to clients.
- **core/**, the client without a user interface, in Kotlin. Compiled to machine code for the
  command line and to Java bytecode for Android. Only connecting, TLS and SHA-1 are written twice.
- **cli/**, a command line client.
- **app/**, a native Android client. Its priorities, in order: low resource use, and fast rendering and
  scrolling.

# The command line client

    yond                    # start a conversation in this folder
    yond -c                 # go on with the latest one here
    yond list               # all of them, also those started from a phone
    yond open ID            # the first characters of an id are enough
    yond pair 'LINK'        # on another computer, with the link from `yondd pair`

On the daemon's computer, the same user needs no pairing. Several terminals (and later the phone) can have the
same conversation open: each sees everything live, any of them can answer a permission request, and the agent
goes on when all of them have left. In a conversation, enter sends, also while the agent works; alt-enter starts
a new line; esc stops the agent; ctrl-d leaves.

It is a native Linux (x86-64) program: it needs OpenSSL 3 and no Java. Building does need a JDK, and the first
build downloads the Kotlin/Native compiler (about 2 GB in `~/.konan`).

    ./gradlew :cli:linkReleaseExecutableLinuxX64
    install cli/build/bin/linuxX64/releaseExecutable/yond.kexe ~/.local/bin/yond

How it is put together:

- `core`: `Client` stays connected and lets you follow conversations across lost connections, without missing an
  event or getting one twice. `Conversation` turns those events into messages, tool calls, questions and so on.
- `cli`: `Transcript` lays these out. What is finished is printed once and left to the terminal's own scrolling;
  `Screen` redraws only the few rows at the bottom. All text from outside goes through `clean`, so that it cannot
  control the terminal.

Testing (run `uv sync` in `backend/` first; the real daemon takes part, with a fake agent):

    ./gradlew :core:jvmTest :core:linuxX64Test :cli:linuxX64Test :cli:linkDebugExecutableLinuxX64
    uv run --project backend --with pyte pytest -c backend/pyproject.toml cli/tests

# The app

The app does not use `core` yet. Its connection code was written for T3 Code, which this project no longer
uses, and will be replaced; the sections on pairing and live testing below describe that old code. The
conversation screens are skeletons: debug builds show sample data, release builds are empty.

## Running

    scripts/emulator.sh              # build, boot the emulator if needed, install, launch
    scripts/emulator.sh --release    # the same with the optimized build
    scripts/emulator.sh stop

Needs JDK 17+, the Android command-line tools in `$ANDROID_HOME` (default `~/Android/Sdk`) and
KVM. The first run downloads the emulator and a system image, and creates a virtual device
named `yond`; allow several GB of disk space.

Judge performance only on release builds: debug builds are not optimized and are much slower.

## Testing

    ./gradlew testDebugUnitTest      # fast, no device needed
    scripts/test-live.sh             # the same protocol code against a real, throwaway T3 server

Logic stays free of Android classes, which are passed in from `App.kt`, so that it can be unit tested.

## Pairing and connecting

Run `t3 pair` on the computer where T3 runs, then paste the pairing URL into the app (menu, "Pair with
a T3 server") or open the app link on the phone. In the emulator, replace the host with `10.0.2.2`.

1. `GET /.well-known/t3/environment` says who the server is and which protocol it speaks.
2. `POST /oauth/token` trades the one-time code for an access token bound to a key in the Android
   Keystore (DPoP, RFC 9449). It lasts an hour and is renewed at the same address with the same key;
   the pairing ends after 30 days without a renewal.
3. `GET /ws` opens the WebSocket, and a `server.probe` call confirms that it works.

The protocol is T3's own, read from its source at v0.1.18 (`packages/contracts`,
`packages/client-runtime`). It has no compatibility promise beyond `orchestrationProtocolVersion`.

## Keeping it light

- The connection is open only while the app is on screen.
- Classic Views and RecyclerView; no Compose, AppCompat or Material library.
- Plain activities; the system handles back navigation.
- `androidx.core`, `androidx.recyclerview` and OkHttp (for WebSockets) are the only direct dependencies. Weigh any addition by
  what it does to release APK size and startup time.
