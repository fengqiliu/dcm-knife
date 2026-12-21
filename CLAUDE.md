# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

dcm-knife is a DICOM debugging tool for RIS/PACS field engineers, usable as a CLI, a local web UI, or an MCP server. User-facing text (error messages, hints, docs) and code comments are in Chinese. See `AGENTS.md` for the shared contributor rules (style, commit prefixes, PR content); this file adds what you need to work in the code.

## Build and test

JDK 21, Maven 3.9, Node.js 24. Run from the repo root.

```sh
mvn -B -ntp verify                                   # full build + unit (*Test, Surefire) + integration (*IT, Failsafe)
mvn -pl knife-cli -am test -Dtest=OutputContractTest -Dsurefire.failIfNoSpecifiedTests=false  # one test class (or Class#method)
mvn -pl knife-core verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=MppsClientIT  # one integration test, no unit tests
mvn -pl knife-core verify -Pscale -Dit.test=StoreScaleIT            # 100k-file scale test
mvn -pl knife-cli -am verify -Pinterop -Dit.test=DcmtkInteropIT     # needs DCMTK_BIN (and DCMTK_WLM_DIR for worklist)
sh knife-dist/scripts/fetch-jdks.sh && mvn -B -ntp -Pdist -DskipTests package   # four platform ZIPs in knife-dist/target/
```

- `knife-server` runs `npm ci` and `vite build` from `knife-ui/` during `generate-resources`, writing the UI into `knife-server`'s classpath under `web/`. Any build touching `knife-server` or downstream therefore needs Node/npm.
- With `-am`, `-Dsurefire.failIfNoSpecifiedTests=false` is required: otherwise the build fails in `knife-server`, which has no matching test.
- Run from source without building the ZIPs (use `:` instead of `;` outside Windows; `--home` keeps `config/`, `data/`, `logs/` out of the repo root):
  ```sh
  mvn -q -pl knife-cli -am test-compile org.apache.maven.plugins:maven-dependency-plugin:3.7.0:build-classpath -Dmdep.outputFile=target/cp.txt
  java -cp "knife-cli/target/classes;$(cat knife-cli/target/cp.txt)" io.dcmknife.cli.Main ui --home target/dev-home
  ```
- The OpenCV codecs (JPEG XL, JPEG-LS, JPEG 2000, lossless JPEG) are added only by the `dist` profile. Under `verify` or when running from source, `transcode` fails with `CODEC_UNAVAILABLE` and those previews with `PREVIEW_UNSUPPORTED`; tests replace `LosslessCodec`, and only `phase3-smoke.py <zip> --codecs` exercises the real codecs.
- UI changes show up in that running server after a page reload, with no restart: `npm --prefix knife-ui run build -- --outDir ../knife-server/target/classes/web`. Without `--outDir` the bundle goes to `knife-ui/dist`, which nothing serves.
- There is no linter, and `knife-ui` has no tests or dev-server proxy of its own; the UI is covered by `UiCommandTest` (strings in the built bundle) and the smoke scripts.
- `scale` and `interop` JUnit tags are excluded by default (`surefire.excludedGroups` in the root POM); the profiles re-enable them.
- ZIP smoke tests: `knife-dist/scripts/smoke.cmd|smoke.sh <zip>`, plus `phase2-smoke.py <zip>`, `phase3-smoke.py <zip> [--codecs|--scale]`, and `python -B knife-dist/scripts/mcp-trial.py <zip>` (Python 3.11+, needs the `.sha256` next to the ZIP).
- Native window and installer (Windows only; need Rust with the MSVC linker, and NSIS 3). Both packaging scripts write to `knife-dist/target/`:
  ```sh
  cargo test --locked --manifest-path knife-shell/Cargo.toml
  cargo build --release --locked --manifest-path knife-shell/Cargo.toml
  python knife-dist/scripts/package-shell.py
  python -B knife-dist/scripts/shell-smoke.py <main win-x64 zip> <shell zip>
  python knife-dist/scripts/package-installer.py <main win-x64 zip> <shell zip>
  python -B knife-dist/scripts/installer-smoke.py <setup exe>   # installs to a temp directory, then uninstalls
  ```
- CI (`.github/workflows/ci.yml`) runs `verify` on Ubuntu, Windows and macOS, then smoke-tests each ZIP on its own platform, plus the shell and installer on Windows. `nightly.yml` runs the `interop` and `scale` profiles.

## Architecture

Modules (dependency order): `knife-core` → `knife-server` → `knife-cli` → `knife-dist`; `knife-ui` is a Vue 3 + Vite app built by `knife-server`, not a Maven module.

- **knife-core** (`io.dcmknife.core.*`): all DICOM logic on dcm4che 5 — SCU services (`scu`, `stgcmt.CommitClient`, `mpps.MppsClient`), simulated SCPs (`scp`, `mwl`, `mpps`, `qr` with a SQLite index), file ops (`dump`, `edit`, `anon`, `gen`, `charset`, `image`), association diagnosis (`diag`), node config and portable paths (`config`). Services take a `StopSignal` for cancellation and report progress through `event.EventSink`.
- **Batch file rewriting**: `edit`, `anon`, `charset fix` and `transcode` all run on `dicom.BatchRewriter`, which owns the directory walk, skip rules, `.bak` backups, per-file failure isolation and `batch` events. Use `run` to change a dataset (keeps the transfer syntax) and `runFiles` with a `FileStep` to change the pixel encoding (verified before the output is replaced). Write files with `FileWriteSupport.writeAtomically`, not directly and not through the system temp directory, which would leave patient data behind if interrupted.
- **Outbound associations** go through `core.net.ScuConnector` (except the C-MOVE sub-operations of `qr.QrScp`, which connect directly and without TLS), which applies timeouts and TLS and saves a diagnosis report for every attempt, failed ones included. TLS is a per-node setting (`Node.tls`, or `--tls` / `--tls-insecure` from `NetworkOptions`); `TlsMaterial` trusts the JDK roots plus `config/tls/ca/` and reads an optional `config/tls/client.p12` (password from `DCMKNIFE_TLS_PASSWORD`). When copying a `Node`, carry `tls` along. The SCPs do not speak TLS.
- **Result model** (`core.result`): every operation yields a `CommandResult` (ok, result payload, warnings, error, optional diagnosis). Failures are `KnifeException` carrying an `ErrorCode`. `ErrorCode` is a stable, append-only enum that also defines exit codes: 1 DICOM-level failure, 2 argument/environment error, 3 confirmation required. Never rename existing values; the same applies to `WarningCodes`. `UiServer.statusOf` maps error codes to HTTP status and defaults to 500, so give a new client-side error its own case there.
- **knife-cli** (`io.dcmknife.cli`): picocli commands in `commands/`. The pattern (see `EchoCommand`) is: `call()` → `Runner.execute(ctx, NAME, this::run, renderFn)`. `run` calls a core service and returns a `CommandResult`; `Runner` converts exceptions to error results, writes output via `OutputWriter` in the chosen `--format` (text / json / jsonl), and returns the exit code. Text rendering lives in the command or `text/`; structured stdout must stay free of diagnostics (those go to stderr via `StderrEventSink`, events to stdout only in jsonl via `JsonlEventSink`).
- **JSON contract**: `knife-cli/src/main/resources/schemas/` holds `envelope.schema.json`, `<cmd>.result.schema.json`, and `<cmd>.events.schema.json`; `SchemaCatalog` maps commands to schemas (edit/anon/gen/transcode/charset fix share `batch` events). `OutputContractTest`, `AllCommandsContractTest`, and `ContractAssertions` validate real output against these schemas — when a result/event record changes, update the schema and these tests together.
- **MCP** (`cli/mcp`): `dcmknife mcp` is a stdio JSON-RPC server. `CommandTools` generates the tool list from the picocli command model (same source as `capabilities`) and invokes leaf commands in-process via `Main.run` with `--format json`. `ui`, `mcp`, and `scp_*` are excluded (SCPs run as `BackgroundServices`); options like `--confirm-production` are hidden so production confirmation stays human (`Guards`). `PhiMasker` masks patient identity fields by default, matching on DICOM keywords (`patientId`, any PN attribute), so a result field with another name, or free text containing patient values, reaches the model unmasked; file access is restricted to `--root` and `<home>/data/`. Adding a CLI command/option automatically changes the MCP tool surface, but the path restriction does not follow: file and directory parameters must be listed by hand in `Guards.PATH_PARAMS`, and no test catches an omission.
- **HL7 v2** (`core.hl7`, CLI `hl7 dump|send` and `scp hl7`): own parser and MLLP code, no library, so that raw bytes survive for charset diagnosis. Decode before splitting fields: the second byte of a GBK character can equal `|`, `^`, `\` or `~`. Any value taken from a message must sit in an object that carries `hl7Path`, because that is what `PhiMasker` masks by; events, errors and logs must not contain field values. `hl7 send` uses `ProductionGuard.checkHost` (host only, any port), and never resends: a missing or invalid ACK is reported as `UNKNOWN` and stops the batch.
- **knife-server** (`io.dcmknife.server`): Javalin HTTP API for the UI (`dcmknife ui`), one `*Api` class per area. Long-running operations go through `TaskRegistry` / `TaskSnapshot` (in-memory, lifetime of the UI process). `FileScope` / `UiAccess` restrict filesystem and network exposure (binds to localhost by default; `0.0.0.0` requires `--token`). The UI in `knife-ui/src` uses hash routes defined in `App.vue` and calls the API through `api.js`, which adds the `X-Dcmknife-Request` header that non-GET requests need.
- **knife-shell**: optional Tauri 2 window for Windows, a standalone Cargo project outside the Maven build. It runs the packaged launcher as `ui --no-open --exit-with-stdin --format json`, holds the backend's stdin (closing it is the only way it stops the backend), asks `GET /api/activity` before closing, and passes dropped paths to the page as plain DOM events (`dcmknife-drop`, `dcmknife-drag`, handled in `FilePicker.vue`). The page must not depend on Tauri APIs. Ships as a separate ZIP built by `knife-dist/scripts/package-shell.py` and checked by `shell-smoke.py`.
- **Windows installer**: `knife-dist/installer/dcmknife.nsi` (NSIS 3, per-user, no admin), built from the main and shell ZIPs by `package-installer.py` and checked by `installer-smoke.py`. It keeps the portable layout: state stays in the install directory, upgrades replace only program files, and uninstall keeps `config/`, `data/`, `logs/` unless the user chooses otherwise.
- **knife-dist**: jlink runtimes per platform (JDK modules are listed by hand in `jlink.modules` in its POM; a dependency that needs another module passes `verify` and fails only in the ZIP), launchers (`dcmknife.cmd`, `dcmknife`), ZIP assembly under the `dist` profile, and the field guide `knife-dist/docs/现场使用说明.md`.

Portable layout: by default `config/`, `data/` (jobs, received images, anon maps), and `logs/` sit next to the launcher; `--home <dir>` overrides (`core.config.AppPaths`).

## Conventions worth knowing

- Production safety: `store`, `move`, `commit`, and `mpps` against a production node require `--confirm-production <node>` every time. `ProductionGuard` also matches unsaved or aliased targets with the same host and port, so pass it the saved node list. The HTTP API reports a missing confirmation as 409. Edits write to a new directory by default and in-place overwrite keeps a `.bak`. Preserve these guards.
- A new command touches more than its class: register it in `KnifeCommand`, add `<cmd>.result.schema.json` (and events schema if it streams), extend `AllCommandsContractTest` and the command list in `CapabilitiesCommandTest`, update `Guards.PATH_PARAMS` (plus `CommandTools.PROGRESS_COMMANDS` if it streams progress, and `SchemaCatalog.EVENTS_ALIASES` if it reuses `batch` events), and document it in `README.md` and the field guide. Complete examples including the API and UI: commit `d961456` (network command, MPPS SCU) and `git diff da07d9b 6cd1f6a` (batch file command, `transcode`).
- Tests: synthesize DICOM with `TestDicom` (from `knife-core`'s test-jar, also used by `knife-server`/`knife-cli` tests); CLI tests use `CliHarness`; network tests use loopback peers.
- Design specs, plans, and acceptance records live in `docs/superpowers/` (`specs/`, `plans/`, `phase*-acceptance-*.md`) — check them before changing a feature's behavior.
