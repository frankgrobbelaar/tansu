# CLAUDE.md

## Project

Tansu (箪笥) is a personal Android file manager. Access to a home NAS is a first-class feature, both on the home network and remotely via Tailscale. Tailscale runs as the system VPN through its own app, so tansu doesn't integrate with it; it just connects to the NAS by its tailnet name or IP.

It exists because the file managers on the Play Store are poorly written, dated-looking, paid or full of ads. Tansu should be the opposite:

- Clean, modern UI.
- Solid, well-structured code.
- No ads, tracking, analytics or paywalls.

## Product

Decided with the owner on 2026-11-12:

- No sign-in and no accounts: tansu stores nothing about the user. The only secrets are server credentials, kept encrypted on the phone.
- Tansu opens on the phone's own storage. The user adds SMB and SFTP servers, and each becomes a drawer they can browse just like the phone.
- A modern file manager without the bells and whistles: browse, open, cut, copy, paste, rename, new folder, delete and share, working the same on the phone and on servers.
- Tansu is a share target: any number of files shared from any app (Gallery, My Files and others) can be saved to any drawer.
- Every operation shows its progress (what, how far, how long) in the app and in a notification. Transfers can be paused, and any operation can be cancelled.
- No automatic backups or sync.
- Deleting asks once, saying what, how much and where, then deletes for good. There's no trash.
- Sideloaded only, never on a store: the owner shares the APK with people they know (2026-11-12: "we are not going to publish this app onto any playstore, it will be side loaded", "I will distribute the apk to people who I know will use it"). Releases go on GitHub, and tansu updates itself from there; see [docs/releasing.md](docs/releasing.md). Keep the release signing key safe: losing it means everyone reinstalls.
- Besides the user's own servers, tansu only contacts GitHub, to look for a new version at most once a day; that check can be turned off. The owner agreed to both on 2026-11-12.
- The core flows: first run, adding a server, browsing, opening a file, copying or moving, managing files, sharing in, and a server that can't be reached.
- The full spec is [docs/spec.md](docs/spec.md); the planned architecture is [docs/architecture.md](docs/architecture.md).

## Repository

- Public and MIT-licensed. Doesn't accept contributions, but forks are welcome.
- Work directly on `main`. No feature branches or PRs, apart from the ones Dependabot opens.
- `release` is the branch tansu's users get updates from (the owner, 2026-11-12: "The release branch will be what tansu will use to receive updates"). It only moves forward to a commit on `main`, which publishes that version; nothing is committed to it directly. Every release also refreshes a downloads page on GitHub Pages, as for Kura and Maku, so the owner can send people one link (2026-11-12: "In that way we can just send people the link to download the latest apk"). The page must look good and explain that tansu isn't on the Play Store on purpose, and how to install it. See [docs/releasing.md](docs/releasing.md).
- Build in iterations (develop, test, review, repeat), tracked in [docs/plan.md](docs/plan.md). Push a slice only when every check passes.
- LF line endings everywhere except Windows scripts (`*.bat`, `*.cmd`), enforced by `.gitattributes`. Editor settings are in `.editorconfig`.

## Tech stack

- Native Android: Kotlin + Jetpack Compose with Material 3 Expressive. Minimum SDK 34; the main device is a Galaxy S24.
- One activity. ViewModels expose state as `StateFlow`; coroutines and Flow for async work; Navigation 3.
- Manual dependency injection to start; Hilt only if the app grows.
- Storage backends, all behind one file-system interface: phone storage (`java.nio` with All files access, `MANAGE_EXTERNAL_STORAGE`), SMB (smbj) and SFTP (sshj). NFS is deliberately out of scope.
- DataStore for settings and saved servers; SMB and SFTP passwords encrypted with an Android Keystore key.
- Coil 3 for pictures and thumbnails, Media3 for video and Android's `PdfRenderer` for PDFs. Jobs (copy, move, delete) run in a data sync foreground service. User-initiated data transfer jobs were the first plan, but Android makes them wait for a network, which a copy on the phone alone doesn't need (changed 2026-11-12, while building jobs).
- One `:app` module, Gradle Kotlin DSL with a version catalog.
- Gradle 9.9 with AGP 9.5 and Kotlin 2.5; compile SDK 37.2 (newer Compose needs it), target SDK 37, minimum 34. Versions live in `gradle/libs.versions.toml`.

## Commands

Run from the repo root (details in [docs/development.md](docs/development.md)):

- `./gradlew check assembleDebug`: every check CI runs (Spotless, detekt, Android Lint, unit tests) and a debug build. It must pass before every push.
- `./gradlew spotlessApply`: fix formatting.
- `./gradlew installDebug`: install on the emulator or a phone.

## Design

- The look is **Kiri** (桐, paulownia): calm and warm, sand and paper surfaces, a wood-brown accent with sage, Figtree, soft corners and calm motion. The owner picked it from three directions (2026-11-12: "Lets go with Kiri, its very nice").
- Tokens and rules: [docs/design.md](docs/design.md). Boards: the [Tansu Design canvas](https://claude.ai/artifact/HCxYiAaQqE7Qr8RqXmuDXB), snapshotted in [docs/design/](docs/design/README.md). The canvas holds the language, all ten workflows and the Kit of shared parts (top bar, drawers, path, file row, job card, navigation bar).
- Build screens to the boards and tokens; don't change the look unasked.

## Docs

[docs/README.md](docs/README.md) is the map. Docs explain how things work; this file records what was decided. Update docs in the same commit as the code they describe. `docs/design/` is generated by `scripts/design-snapshot.mjs`; don't edit it by hand.

## Code style

Lean, simple, clean-to-read code comes first. Linting and formatting are strict: zero warnings, no baselines.

- Formatting: ktfmt (kotlinlang style) via Spotless, which also covers `.gradle.kts`, XML, YAML and Markdown.
- Static analysis: detekt with zero issues allowed, plus the compose-rules plugin.
- Android Lint and the Kotlin compiler treat warnings as errors.
- CI fails on any finding, and a pre-commit hook runs Spotless and detekt.

## Principles

### Android (Kotlin + Compose)

1. Unidirectional data flow: one immutable `UiState` per screen, exposed as a `StateFlow`. Composables are stateless and take state and callbacks as parameters.
2. Clear layers: UI → ViewModel → repository → data source, with one owner per piece of data. The UI never touches smbj, sshj or `java.nio` directly.
3. Main-safe structured concurrency: suspend functions move themselves to `Dispatchers.IO`. Work is scoped and cancellable; no `GlobalScope`.
4. Design for flaky networks: timeouts on every remote call, reconnects on dropped sessions, typed errors the UI can explain.
5. Respect the lifecycle: `collectAsStateWithLifecycle()`, survive process death, and run long transfers as user-initiated jobs or a foreground service, never in a ViewModel.
6. Fast lists: immutable UI models, stable lazy-list keys, no sorting or filtering during composition. Judge performance on release builds.
7. Secure by default: credentials encrypted with an Android Keystore key and excluded from backups, SFTP host keys saved on first connect and checked after, no secrets in logs, minimal permissions.
8. One design system: Material 3 theme tokens, dynamic colour, dark theme, edge-to-edge, predictive back, accessible touch targets and content descriptions.
9. Test at the right level: unit tests against a fake file system, backend tests against real Samba and OpenSSH servers, a few Compose UI tests for key flows. CI runs it all.
10. Simple until it hurts: one module, manual dependency injection, Jetpack first. Every extra library has to earn its place.

### General

1. Keep it simple.
2. You aren't gonna need it: build for today's requirements.
3. Don't repeat yourself, but wait until something repeats three times before abstracting it.
4. High cohesion, low coupling.
5. Make illegal states unrepresentable.
6. Fail fast and loudly; never swallow exceptions.
7. Write for the reader: clear names, small functions, comments that explain why.
8. Make it work, then right, then fast. Optimise only what measurements show is slow.
9. Small, safe steps: every commit builds and passes the tests.
10. Leave it better than you found it.
