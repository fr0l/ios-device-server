# isim — iOS simulators for AI agents

`isim` is a command-line client for [ios-device-server](../device-server). An agent (Claude Code, Codex,
Cursor), a CI job or a test shard leases a simulator from the host pool, installs a CI simulator build, drives
the app through its accessibility tree, takes screenshots, video and logs, runs XCTest bundles, and releases the
simulator.

## Build

Requires GraalVM 25 (`mise install` in this directory).

```bash
./gradlew test                 # unit tests and a CLI smoke test against a fake server
./gradlew nativeCompile        # build/native/nativeCompile/isim, a single executable
./gradlew installDist          # JVM fallback: build/install/isim/bin/isim (e.g. Linux without a native build)
```

Put `isim` on your `PATH`. Native executables are per OS and architecture; build them on the target platform.

After changing tools or upgrading dependencies, regenerate the native-image metadata and check the native build:

```bash
./gradlew test -PnativeAgent
./gradlew nativeCompile test --tests '*CliSmokeTest' -PnativeSmoke
```

## Configure

| Setting | Environment | Config file (`~/.config/isim/config.json`) |
|---|---|---|
| Server or hub URL | `ISIM_URL` | `"url"` |
| Bearer token | `ISIM_TOKEN` | `"token"` |
| Config file path | `ISIM_CONFIG` | |

```json
{"url": "http://device-server.example.com:4567", "token": "<token>"}
```

The environment overrides the file. Keep the file private (`chmod 600`). The token is sent only to the
configured origin. `--url` overrides the URL for one command.

The last simulator created from a git worktree is the default target, so `--id` is optional. State lives in
`~/.local/state/isim/`.

## Use

```bash
isim create --build-id 12345678 --launch --json    # lease, install, launch
isim ax tree
isim ax tap --ax-unique-id login_button
isim type "user@example.com"
isim ax wait-for --ax-label "Welcome" --timeout 20
isim screenshot shot.jpg
isim app-log com.example.app --tail 200
isim delete
```

A local build works the same way: `--app App.zip` hashes the archive, uploads it only if the host does not have
it yet, then installs it by sha256. `isim upload App.zip` uploads without a simulator, e.g. to several hosts
before a run.

```bash
isim create --app ~/Downloads/App-iphonesimulator.zip --launch --json
isim install --app ~/Downloads/App-iphonesimulator.zip    # a new build: uploaded once, cached on the host
```

`isim --help` lists every command; `isim <command> --help` shows its flags. With
`--json` a command prints one JSON value; errors print `{"ok": false, "error": {"code", "message", "details"}}`.
Exit codes: 0 success, 1 tool error, 2 usage error.

## Tools

| Area | Commands |
|---|---|
| Lease | `pool`, `create`, `list`, `get`, `reset`, `delete` |
| Apps | `artifacts`, `upload`, `install`, `list-apps`, `launch-app`, `terminate-app`, `uninstall-app`, `open-url` |
| UI | `ax tree`, `ax tap`, `ax set-value`, `ax wait-for`, `tap`, `long-press`, `type`, `press-key`, `swipe`, `scroll`, `perform` |
| Observe | `screenshot`, `record start` / `record stop -o file.mp4`, `app-log`, `syslog`, `crashes` |
| Tests | `test start` / `status` / `results` / `cancel` |
| Feedback | `feedback` — stored in `~/.local/state/isim/feedback.jsonl` while the server has no feedback endpoint |
