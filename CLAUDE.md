# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

dcm-knife is a DICOM debugging tool for RIS/PACS field engineers, usable as a CLI, a local web UI, or an MCP server. User-facing text (error messages, hints, docs) and code comments are in Chinese. See `AGENTS.md` for the shared contributor rules (style, commit prefixes, PR content); this file adds what you need to work in the code.

## Build and test

JDK 21, Maven 3.9, Node.js 24. Run from the repo root.

```sh
mvn -B -ntp verify                                   # full build + unit (*Test, Surefire) + integration (*IT, Failsafe)
mvn -pl knife-cli -am test -Dtest=OutputContractTest # one test class; -am builds required modules
mvn -pl knife-cli -am test -Dtest=EchoCommandTest#methodName -Dsurefire.failIfNoSpecifiedTests=false  # one method
mvn -pl knife-core verify -Pscale -Dit.test=StoreScaleIT            # 100k-file scale test
mvn -pl knife-cli -am verify -Pinterop -Dit.test=DcmtkInteropIT     # needs DCMTK_BIN (and DCMTK_WLM_DIR for worklist)
sh knife-dist/scripts/fetch-jdks.sh && mvn -B -ntp -Pdist -DskipTests package   # five platform ZIPs in knife-dist/target/
```

- `knife-server` runs `npm ci` and `vite build` from `knife-ui/` during `generate-resources`, writing the UI into `knife-server`'s classpath under `web/`. Any build touching `knife-server` or downstream therefore needs Node/npm.
- `scale` and `interop` JUnit tags are excluded by default (`surefire.excludedGroups` in the root POM); the profiles re-enable them.
- ZIP smoke tests: `knife-dist/scripts/smoke.cmd|smoke.sh <zip>`, plus `phase2-smoke.py`, `phase3-smoke.py [--codecs]`, and `python -B knife-dist/scripts/mcp-trial.py <zip>` (Python 3.11+, needs the `.sha256` next to the ZIP).

## Architecture

Modules (dependency order): `knife-core` → `knife-server` → `knife-cli` → `knife-dist`; `knife-ui` is a Vue 3 + Vite app built by `knife-server`, not a Maven module.

- **knife-core** (`io.dcmknife.core.*`): all DICOM logic on dcm4che 5 — SCU services (`scu`, `stgcmt`), simulated SCPs (`scp`, `mwl`, `mpps`, `qr` with a SQLite index), file ops (`dump`, `edit`, `anon`, `gen`, `charset`, `image`), association diagnosis (`diag`), node config and portable paths (`config`). Services take a `StopSignal` for cancellation and report progress through `event.EventSink`.
- **Result model** (`core.result`): every operation yields a `CommandResult` (ok, result payload, warnings, error, optional diagnosis). Failures are `KnifeException` carrying an `ErrorCode`. `ErrorCode` is a stable, append-only enum that also defines exit codes: 1 DICOM-level failure, 2 argument/environment error, 3 confirmation required. Never rename existing values.
- **knife-cli** (`io.dcmknife.cli`): picocli commands in `commands/`. The pattern (see `EchoCommand`) is: `call()` → `Runner.execute(ctx, NAME, this::run, renderFn)`. `run` calls a core service and returns a `CommandResult`; `Runner` converts exceptions to error results, writes output via `OutputWriter` in the chosen `--format` (text / json / jsonl), and returns the exit code. Text rendering lives in the command or `text/`; structured stdout must stay free of diagnostics (those go to stderr via `StderrEventSink`, events to stdout only in jsonl via `JsonlEventSink`).
- **JSON contract**: `knife-cli/src/main/resources/schemas/` holds `envelope.schema.json`, `<cmd>.result.schema.json`, and `<cmd>.events.schema.json`; `SchemaCatalog` maps commands to schemas (edit/anon/gen/charset fix share `batch` events). `OutputContractTest`, `AllCommandsContractTest`, and `ContractAssertions` validate real output against these schemas — when a result/event record changes, update the schema and these tests together.
- **MCP** (`cli/mcp`): `dcmknife mcp` is a stdio JSON-RPC server. `CommandTools` generates the tool list from the picocli command model (same source as `capabilities`) and invokes leaf commands in-process via `Main.run` with `--format json`. `ui`, `mcp`, and `scp_*` are excluded (SCPs run as `BackgroundServices`); options like `--confirm-production` are hidden so production confirmation stays human (`Guards`). `PhiMasker` masks patient identity fields by default; file access is restricted to `--root` and `<home>/data/`. Adding a CLI command/option automatically changes the MCP tool surface.
- **knife-server** (`io.dcmknife.server`): Javalin HTTP API for the UI (`dcmknife ui`), one `*Api` class per area. Long-running operations go through `TaskRegistry` / `TaskSnapshot` (in-memory, lifetime of the UI process). `FileScope` / `UiAccess` restrict filesystem and network exposure (binds to localhost by default).
- **knife-dist**: jlink runtimes per platform, launchers (`dcmknife.cmd`, `dcmknife`), ZIP assembly under the `dist` profile, and the field guide `knife-dist/docs/现场使用说明.md`.

Portable layout: by default `config/`, `data/` (jobs, received images, anon maps), and `logs/` sit next to the launcher; `--home <dir>` overrides (`core.config.AppPaths`).

## Conventions worth knowing

- Production safety: `store`, `move`, and `commit` against a production node require `--confirm-production <node>` every time; edits write to a new directory by default and in-place overwrite keeps a `.bak`. Preserve these guards.
- Tests: synthesize DICOM with `TestDicom` (from `knife-core`'s test-jar, also used by `knife-server`/`knife-cli` tests); CLI tests use `CliHarness`; network tests use loopback peers.
- Design specs, plans, and acceptance records live in `docs/superpowers/` (`specs/`, `plans/`, `phase*-acceptance-*.md`) — check them before changing a feature's behavior.
