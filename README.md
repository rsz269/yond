<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
    <img src="docs/logo-light.svg" alt="yond" width="280">
  </picture>
</h1>

Talk to a coding agent on your computer from your phone or terminal.

- **[backend/](backend/README.md)**, a small Python daemon. It keeps the agent (`agy acp`) running, records
  its conversations, and serves them to clients.
- **core/**, the client without a user interface, in Kotlin. Compiled to machine code for the
  command line and to Java bytecode for Android. Only connecting, TLS and SHA-1 are written twice.
- **cli/**, a command line client.
- **app/**, a native Android client on top of `core`. Its priorities, in order: low resource use, and fast rendering and
  scrolling.

# The command line client

    yond                    # start a conversation in this folder
    yond -c                 # go on with the latest one here
    yond list               # all of them, also those started from a phone; ? needs an answer, ▸ works, ● is open in a terminal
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

Pair with the QR code or link from `yondd pair`. Then: all conversations, live; what the agent says, does and
asks, as it happens; new conversations in any folder. Hold a conversation to delete it, or anything in one to
copy it. Tap a tool call to see its output or changes. The top shows the model, how full its context is, and how much of
`agy`'s limits is used; tap it for more.

Every conversation that has been opened is kept on the phone in full, until it is deleted or the phone is
unpaired, so it opens at once and can be read offline. Only what is new comes over the network. Messages
written offline are sent when there is a connection, but are lost if Android ends the app before that.

`Backend` holds the connection and the list, `Chat` one open conversation, `Cache` the files (a line for each
event), and `Transcript` turns a conversation into rows and tells which of them have changed. None of them
knows Android. Every block of an answer is a row of its own, so that while text comes in only the last one is
laid out again.

## Running

    ./gradlew :app:assembleRelease   # app/build/outputs/apk/release/app-release-N.apk; N counts commits
    scripts/emulator.sh              # build, boot the emulator if needed, install, launch
    scripts/emulator.sh --release    # the same with the optimized build
    scripts/emulator.sh stop

Needs JDK 17+, the Android command-line tools in `$ANDROID_HOME` (default `~/Android/Sdk`) and, for the
emulator, KVM. Its first run downloads the emulator and a system image, and creates a virtual device named
`yond`; allow several GB of disk space. From the emulator, the computer is `10.0.2.2`.

Judge performance only on release builds: debug builds are not optimized and are much slower.

## Testing

    ./gradlew :app:testDebugUnitTest

No device needed. The tests run the real daemon with a fake agent. `ScreensTest` goes through the real screens
with Robolectric, which runs Android's own code for them, and leaves pictures in `app/build/screens`.

## Keeping it light

- The connection is open only while the app is on screen, and a few seconds longer.
- Classic Views and RecyclerView; no Compose, AppCompat or Material library.
- Besides `core`, `androidx.core`, `recyclerview`, `swiperefreshlayout` and Google's code scanner (170 KB, set up only when
  used) are the only direct dependencies. Weigh any addition by what it does to release APK size and startup time.
