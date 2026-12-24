# Security policy

Lyn Kotlin 0.1.0 is **incubating: early, not security-reviewed, may change**.

## Reporting a vulnerability

Please report security problems privately, not in a public issue or pull request: **Security** tab of this repository on GitHub > **Report a vulnerability**. Include the version or commit, and a small `.lynk` app that shows it.

A problem in `server/` may be in [Lyn Java](https://github.com/lynjsx/lyn-java) too, where that code comes from. Say so if you have looked.

## Supported versions

Fixes go into the `main` branch and the latest release. There are no older versions that get them.

## Scope

The compiler, the server, the browser's part (`runtime/dist`), the `lynk` command, the language server, Lyn Studio and Lyn Admin. What an app has to do itself is in [docs/security.md](docs/security.md).
