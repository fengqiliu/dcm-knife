# Repository Guidelines

## Project Structure

- `knife-core` contains dcm4che-based DICOM file, networking, and configuration services.
- `knife-server` contains the Javalin HTTP API behind the web UI, and builds `knife-ui` into its classpath.
- `knife-ui` contains the Vue 3 + Vite web UI. It is not a Maven module.
- `knife-cli` contains the picocli commands, text and structured output, and JSON schemas under `src/main/resources/schemas/`.
- `knife-shell` contains the optional native window for Windows, a standalone Tauri (Cargo) project outside the Maven build.
- `knife-dist` contains the Windows, Linux, and macOS launchers, jlink packaging, the Windows installer script, smoke scripts, and the field guide.

Design and implementation notes live in `docs/superpowers/`.

Java source lives under each Maven module's `src/main/java/io/dcmknife/`, with tests under `src/test/java/` and resources under `src/main/resources/`.

## Build and Run

Use JDK 21, Maven 3.9, and Node.js 24 from the repository root. Maven runs npm to build the web UI.

- `mvn -B -ntp verify` builds the reactor and runs the default unit and integration suites.
- `mvn -pl knife-cli -am test -Dtest=OutputContractTest -Dsurefire.failIfNoSpecifiedTests=false` runs the CLI output contract tests with the required reactor modules.
- Run `sh knife-dist/scripts/fetch-jdks.sh`, then `mvn -Pdist -DskipTests package` to build portable ZIPs in `knife-dist/target/`. Extract the ZIP for your platform and run `dcmknife.cmd version` on Windows or `./dcmknife version` on Linux and macOS. Use `smoke.cmd` or `smoke.sh` in `knife-dist/scripts/` to smoke-test the corresponding ZIP.
- The native window and installer are built separately on Windows and need Rust (MSVC toolchain), Python 3.11+, and NSIS 3. See the source build section of `README.md` for the commands.

## Coding Style

Use UTF-8, two-space indentation, and the existing brace style. Use lower-case packages, PascalCase types, and lowerCamelCase methods and fields. Keep DICOM logic in `knife-core`, HTTP handling in `knife-server`, and argument parsing and presentation in `knife-cli`. Preserve CLI exit codes, JSON/JSONL schemas, and the separation of structured stdout from diagnostic stderr.

## Testing

Use JUnit 5 and AssertJ. Name unit tests `*Test` for Surefire and integration tests `*IT` for Failsafe. Generate synthetic DICOM data with `TestDicom` and HL7 messages with `TestHl7`, and reuse loopback peers for network tests. Cover changed behavior and update schema assertions when the CLI contract changes. The default suite excludes scale and DCMTK interoperability tests. Enable them with `-Pscale` or `-Pinterop` during `verify`. Set `DCMTK_BIN` for interoperability tests and `DCMTK_WLM_DIR` for the worklist fixture case.

GitHub Actions runs `.github/workflows/ci.yml` on every push and pull request: `verify` on Ubuntu, Windows, and macOS, one `-Pdist` build of all four ZIPs (kept for seven days as the `zips` artifact), the smoke scripts on each ZIP's own platform, and the native window and installer build and checks on Windows. `.github/workflows/nightly.yml` runs the DCMTK interoperability and scale suites every night and on manual dispatch.

## Commits and Pull Requests

Follow recent commit prefixes such as `feat:`, `refactor:`, `docs:`, and `build:` with a concise summary. In pull requests, describe the behavior change, link the related issue when available, and record the validation commands, results, and any skipped checks. Include representative output for CLI changes.
