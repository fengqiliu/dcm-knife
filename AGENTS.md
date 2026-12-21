# Repository Guidelines

## Project Structure

- `knife-core` contains dcm4che-based DICOM file, networking, and configuration services.
- `knife-cli` contains the picocli commands, text and structured output, and JSON schemas under `src/main/resources/schemas/`.
- `knife-dist` contains Windows and Linux launchers, jlink packaging, smoke scripts, and the field guide. Design and implementation notes live in `docs/superpowers/`.

Java source lives under each module's `src/main/java/io/dcmknife/`, with tests under `src/test/java/` and resources under `src/main/resources/`.

## Build and Run

Use JDK 21 and Maven from the repository root.

- `mvn -B -ntp verify` builds the reactor and runs the default unit and integration suites.
- `mvn -pl knife-cli -am test -Dtest=OutputContractTest -Dsurefire.failIfNoSpecifiedTests=false` runs the CLI output contract tests with the required reactor modules.
- Run `sh knife-dist/scripts/fetch-jdks.sh`, then `mvn -Pdist -DskipTests package` to build portable ZIPs in `knife-dist/target/`. Extract the ZIP for your platform and run `dcmknife.cmd version` on Windows or `./dcmknife version` on Linux. Use `smoke.cmd` or `smoke.sh` in `knife-dist/scripts/` to smoke-test the corresponding ZIP.

## Coding Style

Use UTF-8, two-space indentation, and the existing brace style. Use lower-case packages, PascalCase types, and lowerCamelCase methods and fields. Keep DICOM logic in `knife-core` and argument parsing and presentation in `knife-cli`. Preserve CLI exit codes, JSON/JSONL schemas, and the separation of structured stdout from diagnostic stderr.

## Testing

Use JUnit 5 and AssertJ. Name unit tests `*Test` for Surefire and integration tests `*IT` for Failsafe. Generate synthetic DICOM data with `TestDicom` and HL7 messages with `TestHl7`, and reuse loopback peers for network tests. Cover changed behavior and update schema assertions when the CLI contract changes. The default suite excludes scale and DCMTK interoperability tests. Enable them with `-Pscale` or `-Pinterop` during `verify`. Set `DCMTK_BIN` for interoperability tests and `DCMTK_WLM_DIR` for the worklist fixture case.

GitHub Actions runs `.github/workflows/ci.yml` on every push and pull request: `verify` on Ubuntu, Windows, and macOS, one `-Pdist` build of all four ZIPs (kept for seven days as the `zips` artifact), and the smoke scripts on each ZIP's own platform. `.github/workflows/nightly.yml` runs the DCMTK interoperability and scale suites every night and on manual dispatch.

## Commits and Pull Requests

Follow recent commit prefixes such as `feat:`, `refactor:`, `docs:`, and `build:` with a concise summary. In pull requests, describe the behavior change, link the related issue when available, and record the validation commands, results, and any skipped checks. Include representative output for CLI changes.
