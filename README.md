<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
    <img src="docs/logo-light.svg" alt="yond" width="280">
  </picture>
</h1>

yond lets you talk to a coding agent on your computer from your phone or browser. It's a small
daemon, an Android app and a web client. It's minimal but usable. It supports Antigravity (`agy acp`)
and Claude Code.

It also does basic sandboxing and orchestration. Agents only get the folder you choose and the tools you
allow, and they can start cloud machines if you say yes. The details are in [backend/README.md](backend/README.md).

I made it because I couldn't install Google's Antigravity Android app where I live.

If you want to use it or fork it, ask your agent how.

Licensed under either [Apache 2.0](LICENSE-APACHE) or [MIT](LICENSE-MIT).
