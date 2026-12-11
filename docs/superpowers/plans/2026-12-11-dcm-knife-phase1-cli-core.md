# dcm-knife 第一步（命令行与核心）实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 交付 `dcmknife` 命令行工具的第一步。功能包括：dump、charset、edit、anon、echo、find、store、move、get，Storage 和 MWL 两个模拟服务端，节点管理和协商诊断，以及 Agent 调用约定。产出 win-x64 和 linux-x64 两个平台的 zip，解压即用。

**Architecture:**
- Maven 多模块：`knife-core` 封装 dcm4che 的全部业务逻辑，`knife-cli` 用 picocli 做命令行外壳，`knife-dist` 负责 jlink 和打 zip。
- core 不依赖 CLI。所有服务返回结构化结果，并通过 `EventSink` 推送事件；CLI 负责把它们渲染成 text、json 或 jsonl。
- 第二步的 `knife-server` 将直接复用 core。

**Tech Stack:** Java 21、dcm4che 5.36.0（core/net/deident/json）、picocli 4.7.7、Jackson 2.x（databind + dataformat-csv）、logback 1.5.x、JUnit 5 + AssertJ、networknt json-schema-validator（仅测试使用）。

**Spec:** `docs/superpowers/specs/2026-12-11-dcm-knife-design.md`

## 开发进度

| 任务 | 状态 | 提交与验证 |
|---|---|---|
| Task 1 工程骨架与输出契约 | 已提交 | `79896af`。13 项契约测试通过，已用打包后的 JAR 验证 GBK 文本和 UTF-8 JSON。 |
| Task 2 便携目录、设置与节点管理 | 已提交 | `23d7847`。干净构建通过 37 项测试，包含 24 项 Task 2 测试。已实测 4 个 Java 进程并发更新节点配置。 |
| Task 3 测试数据工具、文件遍历、TagPath 与 `dump` | 已提交 | `d5d836b`。`mvn -B -ntp verify` 通过 86 项测试，包含 `knife-core` 61 项和 `knife-cli` 25 项。 |
| Task 4 字符集诊断与修复 | 开发中 | 已有测试及首次编译失败记录。验收包含 `charset check/fix`、`dump --charset-check` 和全量回归。 |

## Global Constraints

- 运行与编译环境：Java 21（`maven.compiler.release=21`），Maven 3.9 及以上。
- dcm4che 固定为 **5.36.0**。编写本计划时它是最新稳定版，所以没有用设计文档里写的 5.34.x，这是有意的偏离。它不在 Maven Central 上，根 pom 需要声明仓库 `https://www.dcm4che.org/maven2/`。
- 其余依赖各自取最新稳定版，并在根 pom 的 `<dependencyManagement>` 中固定版本号。
- groupId 为 `io.dcmknife`，根包为 `io.dcmknife`，命令名为 `dcmknife`，主类为 `io.dcmknife.cli.Main`。
- 退出码：0 成功；1 DICOM 层失败（含文件不是 DICOM、批量任务部分失败）；2 参数或环境错误；3 需要确认但未提供。
- JSON 外层固定为 `{"schema":"dcmknife/v1","command":…,"ok":…,"result":…,"diagnosis":…,"error":{"code","message","hint"},"warnings":[…]}`。`warnings` 是在设计文档基础上的向后兼容扩展。
- json 和 jsonl 模式下，**stdout 只写 JSON**；日志、进度和警告一律写到 stderr。stdout 固定用 UTF-8 编码，与系统默认编码无关。
- 所有面向用户的 `message`、`hint` 和文本输出都用中文；错误码、JSON 字段名和 tag 关键字用英文。
- 默认不覆盖原文件：修改类命令必须二选一，要么指定 `-o <目录>`，要么显式加 `--in-place`（同时生成 `.bak`）。
- 向生产节点执行 store 或 move 时，必须加 `--confirm-production <节点名>`，`--yes` 不能代替。
- 任何命令都不读 stdin，也不会停下来等待输入。
- 便携目录：`--home` 优先，其次是系统属性 `dcmknife.home`（由启动脚本设置），最后是 `~/.dcmknife`。如果目录不可写，退回 `~/.dcmknife`，并给出警告 `HOME_FALLBACK`。
- 每次 git 提交的信息末尾都加上 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`。

## Review Focus

1. **用 `AE@主机:端口` 绕过生产保护**：临时地址如果与某个生产节点的主机和端口相同，也必须当作生产节点处理，要求 `--confirm-production <该节点名>`。测试放在 Task 2 和 Task 10。
2. **中文 Windows 控制台的编码**：控制台代码页是 936 时，text 模式下中文要能正常显示；json 模式下，即使系统默认编码是 GBK，输出到管道的字节也必须是 UTF-8。测试放在 Task 1。
3. **路径中含中文和空格**，例如 `影像 数据/张三`：输入、输出目录和 `--home` 都要正常工作。测试放在 Task 3、Task 5、Task 10。
4. **目录中混有非 DICOM 文件、0 字节文件或 DICOMDIR**：逐个文件记为跳过，批量继续处理，汇总计数正确；DICOMDIR 不能被当作影像发送。测试放在 Task 3、Task 6、Task 10。
5. **批量发送中途对端断开**（A-ABORT 或连接被关闭）：剩余文件记为 `NOT_SENT`，不能被当作成功；`--resume` 只补发失败和未发送的部分。测试放在 Task 10。

---

## 文件结构

```
pom.xml                                   根 pom：模块、版本、dcm4che 仓库
knife-core/src/main/java/io/dcmknife/core/
  result/   CommandResult, KnifeError, KnifeWarning, WarningCodes, ErrorCode, KnifeException, BatchSummary
  event/    EventSink, KnifeEvent
  config/   AppPaths, Settings, SettingsStore, Node, NodeStore, NodeRef, NodeResolver, ProductionGuard
  dicom/    DicomFiles, DicomFileInfo, TagPath, AttributesJson, FileWriteSupport, PathNames
  dump/     DumpService, DumpOptions, DumpNode, DumpResult
  charset/  CharsetCandidates, CharsetDiagnoser, CharsetReport, CharsetFixer
  edit/     EditService, EditRequest
  anon/     AnonService, AnonOptions, AnonMapping
  diag/     ErrorClassifier, RejectExplainer, StatusExplainer, StatusInfo,
            AssociationReport, ReportBuilder, InboundReportMonitor, PduLogCapture, DiagnosisStore
  net/      Timeouts, ScuConnector, Connected, AssociationFailure, StorageSopClasses
  scp/      ReceivedFileWriter, StorageScp, StorageScpOptions, ScpRunner, ScpExitCondition,
            ScpSummary, FirewallAdvisor, Startable
  mwl/      WorklistEntry, WorklistSource, MwlScp, MwlScpOptions
  scu/      EchoService, Level, FindService, FindRequest, StoreScanner, StoreItem, StorePlanner,
            StoreBatch, StoreService, StoreRequest, JobStore, Job, NodeSummary, RetrieveService, RetrieveRequest
knife-core/src/main/resources/io/dcmknife/core/diag/status-codes.tsv
knife-core/src/test/java/io/dcmknife/testing/  TestDicom, TestScp（以 test-jar 形式共享）
knife-cli/src/main/java/io/dcmknife/cli/
  Main, KnifeCommand, GlobalOptions, Runner, CommandContext
  output/   OutputWriter, Format, JsonlEventSink, StderrEventSink
  commands/ VersionCommand, NodeCommand, DumpCommand, CharsetCommand, EditCommand, AnonCommand,
            EchoCommand, ScpCommand, StoreCommand, FindCommand, MoveCommand, GetCommand,
            CapabilitiesCommand, SchemaCommand, NetworkOptions
  text/     各命令的 *TextView（把结果渲染成中文文本）
  logging/  LoggingSetup
knife-cli/src/main/resources/schemas/     envelope.schema.json, <命令>.result.schema.json, <命令>.events.schema.json
knife-cli/src/test/java/io/dcmknife/cli/  CliHarness, ContractAssertions, 各命令的 *CommandTest
knife-dist/                               pom.xml, src/assembly/*.xml, launcher/dcmknife(.cmd), docs/现场使用说明.md, scripts/
```

---

### Task 1: 工程骨架与输出契约

**Files:**
- Create: `pom.xml`, `knife-core/pom.xml`, `knife-cli/pom.xml`
- Create: `knife-core/src/main/java/io/dcmknife/core/result/{CommandResult,KnifeError,KnifeWarning,WarningCodes,ErrorCode,KnifeException}.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/event/{EventSink,KnifeEvent}.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/{Main,KnifeCommand,GlobalOptions,Runner,CommandContext}.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/output/{OutputWriter,Format,JsonlEventSink,StderrEventSink}.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/logging/LoggingSetup.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/VersionCommand.java`
- Create: `knife-cli/src/main/resources/schemas/{envelope,version.result}.schema.json`
- Test: `knife-cli/src/test/java/io/dcmknife/cli/{CliHarness,ContractAssertions,OutputContractTest}.java`

**Interfaces:**
- Produces:
  - `record KnifeError(String code, String message, String hint)`。
  - `record KnifeWarning(String code, String message, String hint)`。
  - `enum WarningCodes`：每个值带 `message()`、`hint()`，以及 `KnifeWarning toWarning(String detail)`。本任务先建一个空的枚举（或只放一个占位值）；后续任务往里追加 `HOME_FALLBACK`（Task 2）、`CHARSET_MISMATCH`（Task 4）、`MAPPING_CONTAINS_PHI`（Task 6）、`FIREWALL_MAY_BLOCK`（Task 9）。
  - `enum ErrorCode`：每个枚举值带 `int exitCode()`、`String message()`、`String hint()`；`KnifeError toError(String detail)` 把 detail 拼到 message 后面。本任务先定义以下值：`INVALID_ARGUMENT(2)`、`FILE_NOT_FOUND(2)`、`IO_ERROR(2)`、`INTERNAL_ERROR(2)`、`NOT_DICOM(1)`、`CONFIRMATION_REQUIRED(3)`、`PRODUCTION_CONFIRMATION_MISMATCH(3)`、`TOO_MANY_FILES_FOR_JSON(2)`。后续任务往里追加值，已有值不允许改名。
  - `class KnifeException extends RuntimeException`，构造器为 `(ErrorCode code, String detail)`，提供 `ErrorCode code()` 和 `KnifeError toError()`。
  - `record CommandResult(String schema, String command, boolean ok, Object result, Object diagnosis, KnifeError error, List<KnifeWarning> warnings)`：
    - 静态方法 `success(String command, Object result)` 和 `failure(String command, KnifeError error, Object result)`；
    - `withDiagnosis(Object)`、`withWarnings(List<KnifeWarning>)`；
    - `int exitCode()`：成功时返回 0，否则按错误码映射，映射关系由 `ErrorCode.valueOf(error.code()).exitCode()` 决定。
  - `interface EventSink { void emit(KnifeEvent e); static EventSink NOOP; }`
  - `record KnifeEvent(String event, Instant ts, Map<String,Object> data)`
  - `Runner.execute(CommandContext ctx, String command, Function<CommandContext, CommandResult> body, TextView view) -> int`：
    - 捕获 `KnifeException` 并转成 failure；
    - 其他异常转成 `INTERNAL_ERROR`，detail 为异常信息；
    - 按格式输出后返回退出码。
  - `interface TextView { void render(CommandResult r, PrintStream out); }`
  - `CommandContext`：提供 `Format format()`、`Path homeOption()`、`EventSink events()`、`PrintStream err()`、`boolean verbose()`。`AppPaths` 类型和 `paths()` 访问器在 Task 2 一起接入。
  - `GlobalOptions`：picocli mixin，定义 `--format text|json|jsonl`（默认 text）、`--home <dir>`、`--verbose`、`--no-color`。
  - `Main.run(String[] args, PrintStream out, PrintStream err) -> int`：供测试注入输出流；`main` 方法调用它后执行 `System.exit`。

- [x] **Step 1: 初始化 Maven 多模块工程**
  - 根 pom 是 packaging=pom，包含 `knife-core` 和 `knife-cli` 两个模块，声明 dcm4che 仓库，用 dependencyManagement 统一版本。
  - knife-core 依赖 dcm4che-core、dcm4che-net、dcm4che-deident、jackson-databind、jackson-dataformat-csv 和 slf4j-api。knife-core 要用 `maven-jar-plugin:test-jar` 导出测试类，供 Task 3 共享。
  - knife-cli 依赖 knife-core、picocli、logback-classic；测试依赖 knife-core 的 test-jar 和 json-schema-validator。
  - 测试统一依赖 junit-jupiter 和 assertj；surefire 排除 `@Tag("scale")` 和 `@Tag("interop")` 两类测试。

- [x] **Step 2: 编写失败的契约测试 `OutputContractTest`**

```java
@Test void versionJsonEnvelope() {
  var r = CliHarness.run("version", "--format", "json");
  assertThat(r.exitCode()).isEqualTo(0);
  JsonNode j = r.stdoutJson();
  assertThat(j.get("schema").asText()).isEqualTo("dcmknife/v1");
  assertThat(j.get("command").asText()).isEqualTo("version");
  assertThat(j.get("ok").asBoolean()).isTrue();
  assertThat(j.at("/result/dcm4cheVersion").asText()).isEqualTo("5.36.0");
  ContractAssertions.assertValid("version", j);
}
@Test void jsonStdoutIsUtf8EvenWhenDefaultCharsetIsGbk() {   // Review Focus 2
  var r = CliHarness.runWithDefaultCharset("GBK", "version", "--format", "json");
  assertThat(r.stdoutBytes()).isEqualTo(r.stdout().getBytes(StandardCharsets.UTF_8));
  assertThat(r.stdoutJson().at("/result/description").asText()).contains("DICOM 对接调试工具");
}
@Test void unknownOptionInJsonModeIsJsonError() {
  var r = CliHarness.run("version", "--format", "json", "--bogus");
  assertThat(r.exitCode()).isEqualTo(2);
  assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  assertThat(r.stdoutJson().at("/error/message").asText()).isNotBlank();
}
@Test void stdoutContainsOnlyJsonInJsonMode() {
  var r = CliHarness.run("version", "--format", "json", "--verbose");
  assertThat(r.stdout().strip()).startsWith("{").endsWith("}");
  assertThatCode(() -> new ObjectMapper().readTree(r.stdout())).doesNotThrowAnyException();
}
@Test void textModeIsChinese() {
  var r = CliHarness.run("version");
  assertThat(r.stdout()).contains("版本");
}
```

  - `CliHarness.run(String... args)` 返回 `CliRun(int exitCode, String stdout, byte[] stdoutBytes, String stderr)`。它在进程内调用 `Main.run`，用 ByteArrayOutputStream 捕获输出流，同时注入一个临时目录作为 `--home`。
  - **CliHarness 的完整 API 在本任务一次建好**，后续任务直接使用：
    - 静态方法：`CliHarness.withTempHome()`、`CliHarness.withHome(Path)`；实例方法 `run(String...)`；
    - `runAsync(String...) -> AsyncRun`，在后台线程中运行，供 SCP 类命令使用。`AsyncRun` 提供 `awaitEvent(String event) -> JsonNode`（读取 jsonl 输出，直到出现该事件，超时 15 秒）和 `await(Duration) -> CliRun`；
    - `CliRun` 提供 `stdoutJson()`、`stdoutJsonLines() -> List<JsonNode>`、`lastJsonLine()`。
  - `ContractAssertions` 同时提供 `assertEventValid(String command, JsonNode line)`，用 `<command>.events.schema.json` 校验 jsonl 中的事件行。
  - `runWithDefaultCharset` 的实现方式：把 text 模式下的 stdout 包装成指定编码的 PrintStream，模拟控制台默认编码；JSON 模式的路径则不应该受这个编码影响。
  - `ContractAssertions.assertValid(String command, JsonNode envelope)` 做两层校验：先用 `envelope.schema.json` 校验外层结构，再用 `schemas/<command>.result.schema.json` 校验 `result` 部分。

- [x] **Step 3: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am test -Dtest=OutputContractTest`
  预期：编译失败，或测试 FAIL。

- [x] **Step 4: 实现输出契约和 `version` 命令**
  - **OutputWriter**：
    - json 和 jsonl 模式下，stdout 一律包装成 `new PrintStream(rawOut, true, UTF_8)`；text 模式直接使用传入的流，保持控制台原有编码。
    - jsonl 模式下，最后一行输出外层 JSON，并在其中加上 `"event":"result"`。
    - JSON 序列化统一使用一个 ObjectMapper：开启 `JavaTimeModule`，空值字段不输出；`diagnosis` 和 `error` 为 null 时省略，`warnings` 始终输出（可以是空数组）。
  - **picocli 参数错误**：通过自定义 `ParameterExceptionHandler` 转成 `INVALID_ARGUMENT`。输出格式按原始参数里的 `--format` 值判断，因为参数解析失败时拿不到解析结果。
  - JSON 和 JSONL 模式的 `--help` 将用法写到 stderr，stdout 为空，退出码为 0。
  - **LoggingSetup.configure(Path logsDirOrNull, boolean verbose)**：用代码方式配置 logback。
    - 根日志级别为 WARN，输出到 stderr；
    - verbose 时，`io.dcmknife` 设为 DEBUG，`org.dcm4che3.net` 设为 INFO；
    - 有日志目录时，额外输出到 `logs/dcmknife.log`，按 10MB 滚动，保留 5 份；
    - **任何 appender 都不能指向 stdout**。
  - **version 命令**的结果为 `{version, dcm4cheVersion, javaVersion, os, arch, description:"DICOM 对接调试工具"}`。其中 dcm4cheVersion 从 `org.dcm4che3.data.Implementation.getVersionName()` 取，或者从 dcm4che 的包元数据取；如果取不到，就在 Maven resources 过滤时写入常量。

- [x] **Step 5: 运行测试，确认通过**

  运行：`mvn -q -pl knife-cli -am test -Dtest=OutputContractTest`
  Windows 11、Java 21.0.8、Maven 3.9.12 下，从干净构建运行 13 项测试，全部通过。覆盖 UTF-8 JSON 和 GBK text 输出、参数错误、JSONL 最终结果与事件、退出码、日志流分离及日志滚动。
  `mvn -B -ntp verify` 通过。从构建后的 JAR 启动 CLI，验证 GBK 文本、UTF-8 JSON 与 stderr 调试日志分流，以及 JSONL 参数错误返回退出码 2。

- [x] **Step 6: 提交**

```bash
git add pom.xml knife-core knife-cli
git commit -m "feat: project skeleton and output contract (envelope, exit codes, version)"
```

---

### Task 2: 便携目录、设置与节点管理

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/config/{AppPaths,ConfigFiles,Settings,SettingsStore,Node,NodeStore,NodeRef,NodeResolver,ProductionGuard}.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/NodeCommand.java`, `knife-cli/src/main/java/io/dcmknife/cli/text/NodeTextView.java`
- Create: `knife-cli/src/main/resources/schemas/node.result.schema.json`
- Modify: `CommandContext`、`Runner`：接入 AppPaths，HOME_FALLBACK 警告写入 warnings
- Test: `knife-core/src/test/java/io/dcmknife/core/config/{AppPathsTest,SettingsStoreTest,NodeStoreTest,NodeResolverTest,ProductionGuardTest}.java`, `knife-cli/src/test/java/io/dcmknife/cli/NodeCommandTest.java`

**Interfaces:**
- Consumes: Task 1 的 `ErrorCode`、`KnifeException`、`CommandResult`。
- Produces:
  - `AppPaths.resolve(Path cliHome /*可为 null*/, String sysProp /*可为 null*/) -> AppPaths`
    - 访问器：`home() config() data() jobs() received() mwl() anon() retrieved() logs() diagnosis()`，以及 `Optional<KnifeWarning> fallbackWarning()`。
    - 子目录对应关系：config、data、`data/jobs`、`data/received`、`data/mwl`、`data/anon`、`data/retrieved`、logs、`logs/diagnosis`。这些目录在首次访问时创建。
  - `record Settings(String localAet, int storeScpPort, int mwlScpPort)`：默认值为 `DCMKNIFE`、`11112`、`11113`，存放在 `config/settings.json`。
  - `SettingsStore(AppPaths).load() -> Settings`。首次加载时写入默认设置，后续加载时允许省略字段以使用默认值。
  - `record Node(String name, String aet, String host, int port, boolean production, String description, TlsConfig tls)`，其中 `record TlsConfig(boolean enabled)`。TLS 字段先预留，固定为 false。
  - `NodeStore(AppPaths)`：提供 `list()`、`find(String name) -> Optional<Node>`、`add(Node n, boolean force)`、`remove(String name)`。
    - 存储文件为 `config/nodes.json`，结构是 `{"version":1,"nodes":[…]}`；
    - 更新时锁定配置，先写同目录临时文件，再原子替换；
    - 新增错误码：`NODE_NOT_FOUND(2)`、`NODE_EXISTS(2)`。
  - `NodeRef.parse(String) -> NodeRef`：可以是具名引用，也可以是 `AE@host:port` 形式的临时地址。正则为 `^([^@\\]{1,16})@([^:@]+):(\d{1,5})$`。
  - `NodeResolver(NodeStore).resolve(NodeRef) -> Node`：临时地址得到的 `Node.name` 为 `null`；如果它的 host 和 port 与某个已保存的**生产节点**相同，就返回那个节点，即名称和 production 标记都沿用它（对应 Review Focus 1）。
  - `ProductionGuard.check(Node target, String confirmProduction /*可为 null*/)`：
    - 目标不是生产节点：直接放行；
    - 是生产节点但没给确认参数：抛出 `CONFIRMATION_REQUIRED`；
    - 给了确认参数但和节点名不一致：抛出 `PRODUCTION_CONFIRMATION_MISMATCH`。
  - 参数校验（违反时报 `INVALID_ARGUMENT`）：AE Title 长度 1–16，不含反斜杠，不能全是空格；端口范围 1–65535。

- [x] **Step 1: 编写失败的测试**

```java
// AppPathsTest
@Test void cliHomeWins(@TempDir Path t) { assertThat(AppPaths.resolve(t.resolve("h"), "/x").home()).isEqualTo(t.resolve("h")); }
@Test void unwritableHomeFallsBackWithWarning(@TempDir Path t) throws IOException {
  Path file = Files.createFile(t.resolve("已存在的文件"));
  String previous = System.setProperty("user.home", t.toString());
  try {
    var p = AppPaths.resolve(file, null);
    assertThat(p.home()).isEqualTo(t.resolve(".dcmknife"));
    assertThat(p.fallbackWarning()).get().extracting(KnifeWarning::code).isEqualTo("HOME_FALLBACK");
  } finally {
    System.setProperty("user.home", previous);
  }
}
@Test void chineseAndSpaceInHome(@TempDir Path t) {           // Review Focus 3
  var p = AppPaths.resolve(t.resolve("影像 数据"), null);
  new NodeStore(p).add(new Node("pacs", "PACS", "10.0.0.1", 104, false, null, null), false);
  assertThat(new NodeStore(p).find("pacs")).isPresent();
}
// NodeResolverTest
@Test void adHocAddressMatchingProductionNodeIsProduction(@TempDir Path t) {   // Review Focus 1
  var store = new NodeStore(AppPaths.resolve(t, null));
  store.add(new Node("prod-pacs", "PACS", "10.1.1.5", 104, true, null, null), false);
  Node n = new NodeResolver(store).resolve(NodeRef.parse("ANYAE@10.1.1.5:104"));
  assertThat(n.production()).isTrue();
  assertThat(n.name()).isEqualTo("prod-pacs");
}
@Test void adHocParse() { var r = NodeRef.parse("STORESCP@127.0.0.1:11112"); assertThat(r.isAdHoc()).isTrue(); }
@Test void aeTooLongRejected() { assertThatThrownBy(() -> NodeRef.parse("ABCDEFGHIJKLMNOPQ@h:1")).isInstanceOf(KnifeException.class); }
// ProductionGuardTest
@Test void yesIsNotEnough() { assertThatThrownBy(() -> ProductionGuard.check(prod, null))
    .extracting("code").isEqualTo(ErrorCode.CONFIRMATION_REQUIRED); }
@Test void wrongNameRejected() { assertThatThrownBy(() -> ProductionGuard.check(prod, "other"))
    .extracting("code").isEqualTo(ErrorCode.PRODUCTION_CONFIRMATION_MISMATCH); }
// NodeCommandTest
@Test void addListRemoveJson() {
  var h = CliHarness.withTempHome();
  assertThat(h.run("node","add","pacs","PACS@10.0.0.1:104","--production","--format","json").exitCode()).isZero();
  var list = h.run("node","list","--format","json").stdoutJson();
  assertThat(list.at("/result/nodes/0/production").asBoolean()).isTrue();
  ContractAssertions.assertValid("node", list);
  assertThat(h.run("node","rm","missing","--format","json").stdoutJson().at("/error/code").asText()).isEqualTo("NODE_NOT_FOUND");
}
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am test -Dtest='AppPathsTest,SettingsStoreTest,NodeStoreTest,NodeResolverTest,ProductionGuardTest,NodeCommandTest'`
  开发前在 `knife-core:testCompile` 复现配置和节点类型缺失导致的编译失败。

- [x] **Step 3: 实现上述类型，以及 `node add|list|rm` 命令**
  - `node add` 的参数为 `<name> <AE@host:port> [--production] [--description <s>] [--force]`。
  - `node list` 的结果为 `{nodes:[…]}`；add 和 rm 的结果为 `{node:{…}}`。
  - CLI 在每个命令执行前调用 `LoggingSetup.configure(paths.logs(), verbose)`。

- [x] **Step 4: 运行测试，确认通过**

  定向测试通过。Windows 11、Java 21.0.8、Maven 3.9.12 上运行 `mvn -B -ntp clean verify`，37 项测试全部通过，其中包括 24 项 Task 2 测试及 13 项 Task 1 回归测试。
  使用打包后的 JAR 验证中文和空格目录、目录优先级和回退、JSONL 删除及错误退出码。4 个独立 Java 进程并发写入同一份 `nodes.json`，读回 4 条记录。

- [x] **Step 5: 提交**

```bash
git add -- knife-core knife-cli docs/superpowers/plans/2026-12-11-dcm-knife-phase1-cli-core.md
git commit -m "feat: portable home, settings and node management with production guard"
```

---

### Task 3: 测试数据工具、文件遍历、TagPath 与 `dump`

**Files:**
- Create: `knife-core/src/test/java/io/dcmknife/testing/TestDicom.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/dicom/{DicomFiles,DicomFileInfo,TagPath,AttributesJson,FileWriteSupport,PathNames}.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/dump/{DumpService,DumpOptions,DumpNode,DumpResult}.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/DumpCommand.java`, `knife-cli/src/main/java/io/dcmknife/cli/text/DumpTextView.java`
- Create: `knife-cli/src/main/resources/schemas/{dump.result,dump.events}.schema.json`
- Test: `knife-core/src/test/java/io/dcmknife/core/dicom/{DicomFilesTest,TagPathTest}.java`, `knife-core/src/test/java/io/dcmknife/core/dump/DumpServiceTest.java`, `knife-cli/src/test/java/io/dcmknife/cli/DumpCommandTest.java`

**Interfaces:**
- Produces:
  - **TestDicom**（测试用的构建器）：
    - 构建：`TestDicom.ct()`、`TestDicom.mr()`；链式设置：`.patient(String name, String id)`、`.study(String uid)`、`.series(String uid)`、`.sop(String uid)`、`.charset(String... codes)`、`.set(int tag, VR vr, String... v)`、`.privateTag(String creator, int tag, VR vr, String v)`。
    - 输出：`.write(Path) -> Path` 生成带 8×8 像素、带文件元信息的显式小端文件；`.attributes() -> Attributes`。
    - `TestDicom.writeRawText(Path p, String declaredCharset, int tag, VR vr, byte[] raw) -> Path`：在指定 tag 上直接写入原始字节，用来构造"声明编码与实际字节不一致"的文件。
    - `TestDicom.writeDicomdir(Path)`：生成一个 DICOMDIR 文件。
  - `DicomFiles.walk(List<Path> inputs) -> Stream<Path>`：递归展开目录，按路径排序，惰性遍历；不跟随符号链接。
  - `DicomFiles.probe(Path) -> DicomFileInfo`
    - `DicomFileInfo` 为 record，字段：`path`、`boolean dicom`、`String sopClassUid`、`String sopInstanceUid`、`String transferSyntaxUid`、`boolean dicomdir`、`long size`、`String notDicomReason`。
    - 判断方法：
      - 有 128 字节前导区加 `DICM` 标记的，读取文件元信息；
      - 否则尝试按隐式小端格式解析到像素数据之前；
      - 0 字节、解析失败或缺少 SOP Class UID 的，记为 `dicom=false`；
      - SOP Class 为 `1.2.840.10008.1.3.10`（媒体存储目录）的，记为 `dicomdir=true`。
  - `TagPath.parse(String) -> TagPath`：
    - 支持的写法：`PatientName`、`00100010`、`(0010,0010)`、`0010,0010`、`Seq[0].Keyword`，还可以加 `:VR` 后缀，如 `00091001:LO`。
    - 方法：`set(Attributes, String value)`（按反斜杠拆成多值）、`remove(Attributes)`、`get(Attributes) -> String`。
    - 私有 tag 必须用十六进制写法；关键字未知时报 `INVALID_ARGUMENT`。
  - `AttributesJson.toSimpleMap(Attributes) -> Map<String,Object>`：键是关键字（私有 tag 用 `(gggg,eeee)`），值是字符串、字符串列表或嵌套的 `List<Map>`。供 find、mwl 和事件输出共用。
  - `FileWriteSupport.writeAtomically(Path target, IOConsumer<OutputStream>)`：先写 `.part` 临时文件，再 move 到目标位置；目标已存在时直接替换。
  - `FileWriteSupport.backupPath(Path) -> Path`：生成备份路径 `x.bak`；如果已存在，依次尝试 `x.bak.1`、`x.bak.2`……
  - `PathNames.safeSegment(String) -> String`：把 `<>:"/\|?*` 和控制字符替换为 `_`，去掉首尾空格和末尾的点；结果为空时返回 `_EMPTY_`。
  - `DumpService.dump(Path file, DumpOptions opts) -> DumpResult`
    - 读取方式：`IncludeBulkData.URI`，不把像素数据读进内存。
    - `DumpResult` 字段：`path`；`fileMeta{transferSyntaxUid, transferSyntaxName, mediaStorageSopClassUid, implementationClassUid, implementationVersionName, sourceAet}`；`List<DumpNode> dataset`；`CharsetReport charset`（可为 null，Task 4 填入）。
    - `DumpNode` 字段：`tag "(gggg,eeee)"`、`keyword`、`vr`、`length`、`List<String> values`、`privateCreator`、`List<List<DumpNode>> items`、`String bulkData`（形如 `"<像素数据 12345 字节>"`）。
    - `DumpOptions(int maxValueLength /*默认 64*/, boolean charsetCheck)`

- [x] **Step 1: 编写失败的测试**

```java
// DicomFilesTest
@Test void mixedDirectory(@TempDir Path d) {                         // Review Focus 4
  TestDicom.ct().write(d.resolve("a.dcm"));
  Files.writeString(d.resolve("readme.txt"), "hi");
  Files.createFile(d.resolve("zero.dcm"));
  TestDicom.writeDicomdir(d.resolve("DICOMDIR"));
  var infos = DicomFiles.walk(List.of(d)).map(DicomFiles::probe).toList();
  assertThat(infos).filteredOn(DicomFileInfo::dicom).hasSize(2);
  assertThat(infos).filteredOn(DicomFileInfo::dicomdir).singleElement().extracting(i -> i.path().getFileName().toString()).isEqualTo("DICOMDIR");
  assertThat(infos).filteredOn(i -> !i.dicom()).extracting(DicomFileInfo::notDicomReason).allMatch(r -> !r.isBlank());
}
// TagPathTest
@ParameterizedTest @ValueSource(strings={"PatientName","00100010","(0010,0010)","0010,0010"})
void sameTag(String s) { assertThat(TagPath.parse(s).leafTag()).isEqualTo(Tag.PatientName); }
@Test void nestedSet() { var a = new Attributes();
  TagPath.parse("ScheduledProcedureStepSequence[0].Modality").set(a, "CT");
  assertThat(a.getNestedDataset(Tag.ScheduledProcedureStepSequence).getString(Tag.Modality)).isEqualTo("CT"); }
@Test void privateNeedsHex() { assertThatThrownBy(() -> TagPath.parse("NoSuchKeyword")).isInstanceOf(KnifeException.class); }
// DumpServiceTest
@Test void dumpShowsSequencePrivateAndBulk(@TempDir Path d) {
  Path f = TestDicom.ct().privateTag("ACME", 0x00091001, VR.LO, "x").write(d.resolve("影像 数据/张三.dcm"));  // Review Focus 3
  DumpResult r = new DumpService().dump(f, DumpOptions.defaults());
  assertThat(r.fileMeta().transferSyntaxUid()).isEqualTo(UID.ExplicitVRLittleEndian);
  assertThat(r.dataset()).anySatisfy(n -> { assertThat(n.tag()).isEqualTo("(0009,1001)"); assertThat(n.privateCreator()).isEqualTo("ACME"); });
  assertThat(r.dataset()).anySatisfy(n -> assertThat(n.bulkData()).contains("像素数据"));
}
// DumpCommandTest
@Test void jsonSingleFileValid() { … ContractAssertions.assertValid("dump", j); }
@Test void jsonlStreamsOneEventPerFileAndContinuesOnBadFile() {
  // 目录内：2 个 DICOM 文件 + 1 个 txt
  var r = h.run("dump", dir.toString(), "--format", "jsonl");
  var lines = r.stdoutJsonLines();
  assertThat(lines).filteredOn(l -> l.path("event").asText().equals("file")).hasSize(2);
  assertThat(lines).filteredOn(l -> l.path("event").asText().equals("file_error")).hasSize(1);
  assertThat(lines.get(lines.size()-1).at("/result/failed").asInt()).isEqualTo(1);
  assertThat(r.exitCode()).isEqualTo(1);
}
@Test void jsonModeOverLimitSuggestsJsonl() {
  var r = h.run("dump", dirWith1001Files.toString(), "--format", "json");
  assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("TOO_MANY_FILES_FOR_JSON");
}
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am test -Dtest='DicomFilesTest,TagPathTest,DumpServiceTest,DumpCommandTest'`
  预期：FAIL。

- [x] **Step 3: 实现上述类型和 `dump <inputs...> [--max-value-length N] [--charset-check]` 命令**

  三种输出格式的行为：

  | 格式 | 单个文件 | 多个文件 |
  |---|---|---|
  | json | `result = DumpResult` | 结果为 `{files:[DumpResult], total, failed}`；文件数超过 1000 时报 `TOO_MANY_FILES_FOR_JSON`，hint 为"请改用 --format jsonl" |
  | jsonl | — | 每个文件输出一个事件 `file`（data 为 DumpResult）或 `file_error`（data 为 `{path, code, message}`），最后一行输出汇总 `{total, failed}` |
  | text | 输出缩进的 tag 树（格式类似 dcmdump），序列项目用 `>` 表示层级 | 文件之间用分隔线隔开 |

  其他要求：
  - 有任何文件失败时，退出码为 1。
  - 处理过程必须是流式的：文本输出和 jsonl 输出都要逐个文件处理，不把所有结果攒在内存里再输出。

- [x] **Step 4: 运行测试，确认通过**

  运行：与 Step 2 相同。
  Windows 11、Java 21、Maven 3.9.12 下运行 `mvn -B -ntp verify`，86 项测试通过，失败、错误和跳过均为 0。`dump --charset-check` 的报告生成由 Task 4 接入。

- [x] **Step 5: 提交**

```bash
git add -A && git commit -m "feat: dicom file probing, TagPath and dump command"
```

---

### Task 4: 字符集诊断与修复（`charset check|fix`，以及 `dump --charset-check`）

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/charset/{CharsetCandidates,CharsetDiagnoser,CharsetReport,CharsetFixer}.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/result/BatchSummary.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/CharsetCommand.java`, `knife-cli/src/main/java/io/dcmknife/cli/text/CharsetTextView.java`
- Create: `knife-cli/src/main/resources/schemas/charset.result.schema.json`
- Modify: `DumpService`：`charsetCheck=true` 时填充 `DumpResult.charset`
- Test: `knife-core/src/test/java/io/dcmknife/core/charset/{CharsetDiagnoserTest,CharsetFixerTest}.java`, `knife-cli/src/test/java/io/dcmknife/cli/CharsetCommandTest.java`

**Interfaces:**
- Produces:
  - **CharsetCandidates**：
    - `ORDER = ["ISO 2022 IR 58", "ISO_IR 192", "GB18030", "GBK", "ISO_IR 100"]`。
    - `String[] dicomValue(String code)`：把编码名转成 (0008,0005) 的值。`ISO 2022 IR 58` 对应 `["", "ISO 2022 IR 58"]`，其余都是单值。
    - `String normalize(String alias)`：把别名转成标准编码名。对应关系：`utf8` → `ISO_IR 192`，`gb18030` → `GB18030`，`gbk` → `GBK`，`ir58` → `ISO 2022 IR 58`，`latin1` → `ISO_IR 100`，不区分大小写；标准名原样返回；无法识别的报 `INVALID_ARGUMENT`。
    - `boolean strictlyValid(String code, byte[] raw)`：判断这段字节能否被该编码严格解码。规则如下：
      - GB18030、GBK、UTF-8：用 `CharsetDecoder` 加 `CodingErrorAction.REPORT` 解码；
      - ISO_IR 100：只要不含 0x80–0x9F 的字节就视为有效；
      - ISO 2022 IR 58：必须含有 `1B 24 29 41`，且用 `SpecificCharacterSet.valueOf(dicomValue).decode(raw, null)` 解码后不含 `\uFFFD`。
    - `String decode(String code, byte[] raw)`
  - **CharsetDiagnoser.diagnose(Attributes) -> CharsetReport**
    - `CharsetReport` 字段：
      - `List<String> declared`；
      - `Verdict verdict`，取值为 `OK`、`NO_NON_ASCII`、`UNDECLARED_NON_ASCII`、`MISMATCH_SUSPECTED`；
      - `String suggested`；
      - `List<Field> fields`，其中 `Field` 包含：`tag`、`keyword`、`vr`、`rawHex`（只取前 64 字节）、`Map<String,String> decodings`（按 ORDER 中每种编码解码的结果）、`List<String> validIn`；
      - `String messageZh`。
  - `record BatchSummary(int total, int succeeded, int skipped, int failed, List<FileFailure> failures /*最多 100 条*/, long durationMs)`，其中嵌套 `record FileFailure(String path, String code, String message)`。edit、anon、charset fix 都用它作为批量处理的汇总结果。
  - **CharsetFixer.fix(Attributes ds, String sourceCode, String targetCode) -> Attributes**
    - targetCode 只能是 `ISO_IR 192` 或 `GB18030`，其他值报 `INVALID_ARGUMENT`。
    - 返回一个新对象，不修改原对象。

- [x] **Step 1: 编写失败的测试**

```java
byte[] GB = "张三".getBytes(Charset.forName("GB18030"));
@Test void latin1DeclaredButGbBytes() {
  var r = diagnose(rawFile("ISO_IR 100", Tag.PatientName, VR.PN, GB));
  assertThat(r.verdict()).isEqualTo(Verdict.MISMATCH_SUSPECTED);
  assertThat(r.suggested()).isEqualTo("GB18030");
  assertThat(r.fields().get(0).decodings().get("GB18030")).isEqualTo("张三");
  assertThat(r.messageZh()).contains("声明").contains("GB18030");
}
@Test void undeclaredUtf8() { var r = diagnose(rawFile(null, Tag.PatientName, VR.PN, "张三".getBytes(UTF_8)));
  assertThat(r.verdict()).isEqualTo(Verdict.UNDECLARED_NON_ASCII); assertThat(r.suggested()).isEqualTo("ISO_IR 192"); }
@Test void declaredUtf8ButGbBytes() { var r = diagnose(rawFile("ISO_IR 192", Tag.PatientName, VR.PN, GB));
  assertThat(r.verdict()).isEqualTo(Verdict.MISMATCH_SUSPECTED); assertThat(r.suggested()).isEqualTo("GB18030"); }
@Test void ir58EscapeDetected() { byte[] ir58 = SpecificCharacterSet.valueOf("", "ISO 2022 IR 58").encode("张三", null);
  var r = diagnose(rawFile("ISO_IR 100", Tag.PatientName, VR.PN, ir58));
  assertThat(r.suggested()).isEqualTo("ISO 2022 IR 58"); }
@Test void consistentGb18030IsOk() { assertThat(diagnose(TestDicom.ct().charset("GB18030").patient("张三","P1")).verdict()).isEqualTo(Verdict.OK); }
@Test void asciiOnly() { assertThat(diagnose(TestDicom.ct().patient("ZHANG^SAN","P1")).verdict()).isEqualTo(Verdict.NO_NON_ASCII); }
@Test void nestedSequenceFieldsAreChecked() { /* 在 RequestAttributesSequence 的项目中写入 GB 字节；断言 fields 中包含该字段 */ }
// CharsetFixerTest
@Test void fixToUtf8RoundTrips(@TempDir Path d) {
  Attributes fixed = CharsetFixer.fix(read(rawFile("ISO_IR 100", Tag.PatientName, VR.PN, GB)), "GB18030", "ISO_IR 192");
  Path out = write(d, fixed); Attributes back = read(out);
  assertThat(back.getStrings(Tag.SpecificCharacterSet)).containsExactly("ISO_IR 192");
  assertThat(back.getString(Tag.PatientName)).isEqualTo("张三");
  assertThat(back.getBytes(Tag.PatientName)).isEqualTo("张三".getBytes(UTF_8));
}
// CharsetCommandTest
@Test void fixRequiresOutput() { assertThat(h.run("charset","fix",f,"--from","gb18030","--to","utf8","--format","json").stdoutJson()
    .at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT"); }
@Test void checkJsonValid() { … ContractAssertions.assertValid("charset", j); }
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am test -Dtest='CharsetDiagnoserTest,CharsetFixerTest,CharsetCommandTest'`
  预期：FAIL。

- [x] **Step 3: 实现诊断逻辑**

  诊断算法按以下顺序执行（这是需要定死的部分）：

  1. 递归遍历数据集，包括序列项目。收集 VR 为 SH、LO、ST、LT、UT、UC、PN 的字段，并且原始字节中含有 ≥0x80 的字节或 ESC（0x1B）。
  2. 一个字段都没收集到 → 结论为 `NO_NON_ASCII`。
  3. 数据集没有声明 (0008,0005) → 结论为 `UNDECLARED_NON_ASCII`。建议编码取 `ORDER` 中第一个能严格解码**全部**字段的编码；对 IR 58 来说，前提是字节里有 ESC。
  4. 声明的编码不能严格解码某个字段 → 结论为 `MISMATCH_SUSPECTED`，建议编码的选取方式同第 3 条。
  5. 声明为 `ISO_IR 100`，但所有字段都能被 GB18030 严格解码，且解码结果含有 CJK 统一汉字（U+4E00–U+9FFF）→ 结论为 `MISMATCH_SUSPECTED`，建议编码为 GB18030。如果同时也能被 UTF-8 严格解码并含有多字节字符，优先建议 `ISO_IR 192`。
  6. 不符合以上任何一条 → 结论为 `OK`。

- [x] **Step 4: 实现修复逻辑**

  `CharsetFixer` 分三步：
  1. 用源编码把每个文本字段的原始字节解码成字符串；
  2. 在新的 Attributes 上先调用 `setSpecificCharacterSet(dicomValue(target))`；
  3. 逐个字段用 `setString` 写回，序列项目要递归处理。

- [x] **Step 5: 实现命令**
  - `charset check <inputs...>`：
    - 结果：`{files:[{path, report}], total, mismatched}`；
    - 存在 MISMATCH 或 UNDECLARED 时，`ok` 仍为 true，但会在 warnings 中加入 `CHARSET_MISMATCH`。这里判定的是"诊断成功完成"，诊断出问题不算命令失败。
  - `charset fix <inputs...> --from <code> --to <code> (-o <dir> | --in-place)`：
    - 写文件统一走 `FileWriteSupport`；
    - 结果：`BatchSummary`。

- [x] **Step 6: 运行测试，确认通过**

  运行：与 Step 2 相同。
  预期：PASS。

- [x] **Step 7: 提交**

```bash
git add -A && git commit -m "feat: charset diagnosis and fix (GB18030/GBK/IR58/UTF-8/Latin1)"
```

---

### Task 5: `edit` 修改 tag

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/edit/{EditService,EditRequest}.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/EditCommand.java`, `knife-cli/src/main/java/io/dcmknife/cli/text/BatchTextView.java`
- Create: `knife-cli/src/main/resources/schemas/{edit.result,batch.events}.schema.json`
- Test: `knife-core/src/test/java/io/dcmknife/core/edit/EditServiceTest.java`, `knife-cli/src/test/java/io/dcmknife/cli/EditCommandTest.java`

**Interfaces:**
- Consumes: `TagPath`、`DicomFiles`、`FileWriteSupport`（Task 3）；`BatchSummary`（Task 4）。
- Produces:
  - `record EditRequest(List<Path> inputs, Map<TagPath,String> sets, List<TagPath> deletes, Path outputDir /*可为 null*/, boolean inPlace)`
  - `EditService.run(EditRequest, EventSink) -> BatchSummary`
    - 每处理一个文件，发出一个事件：`file_done` 带 `{path, output}`，或 `file_error` 带 `{path, code, message}`；
    - 每处理 100 个文件，或全部处理完时，发出 `progress` 事件，带 `{done, total, failed}`。
  - batch 类命令（edit、anon、charset fix）共用同一份事件 schema `batch.events.schema.json`。

- [x] **Step 1: 编写失败的测试**

```java
@Test void setDeleteToOutputDirPreservingRelativePath(@TempDir Path d) {
  Path in = TestDicom.ct().patient("A","P1").write(d.resolve("in/子目录/a.dcm"));
  var s = service.run(new EditRequest(List.of(d.resolve("in")), Map.of(TagPath.parse("PatientID"),"P2"),
      List.of(TagPath.parse("PatientName")), d.resolve("out 目录"), false), EventSink.NOOP);
  Attributes out = read(d.resolve("out 目录/子目录/a.dcm"));
  assertThat(out.getString(Tag.PatientID)).isEqualTo("P2");
  assertThat(out.contains(Tag.PatientName)).isFalse();
  assertThat(read(in).getString(Tag.PatientID)).isEqualTo("P1");   // 原文件不变
}
@Test void inPlaceKeepsBak(@TempDir Path d) { … assertThat(d.resolve("a.dcm.bak")).exists(); /* 第二次再执行 → 生成 a.dcm.bak.1 */ }
@Test void changingSopInstanceUidUpdatesFileMeta(@TempDir Path d) {
  … sets SOPInstanceUID=1.2.3.4 …
  assertThat(readFmi(out).getString(Tag.MediaStorageSOPInstanceUID)).isEqualTo("1.2.3.4");
}
@Test void continuesAfterBadFile(@TempDir Path d) { /* 1 个好文件 + 1 个 txt → succeeded=1, skipped=1；txt 记为 NOT_DICOM */ }
// EditCommandTest
@Test void requiresOutputOrInPlace() { assertThat(h.run("edit", f, "--set","PatientID=X","--format","json").stdoutJson()
   .at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT"); }
@Test void jsonContract() { … ContractAssertions.assertValid("edit", j); }
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am test -Dtest='EditServiceTest,EditCommandTest'`
  预期：FAIL。

- [x] **Step 3: 实现服务和命令**
  - 命令格式：`edit <inputs...> --set TAG=VALUE... --del TAG... (-o <dir> | --in-place)`。
  - 逐个文件读取：用 `DicomInputStream` 加 `IncludeBulkData.YES` 完整读入，确保写回时像素不丢失；写出时保持原来的传输语法。
  - 非 DICOM 文件记为 skipped，有 failed 时退出码为 1。

- [x] **Step 4: 运行测试，确认通过**

  运行：与 Step 2 相同。
  预期：PASS。

- [x] **Step 5: 提交**

```bash
git add -A && git commit -m "feat: edit command with output-dir/in-place+bak and batch events"
```

---

### Task 6: `anon` 脱敏

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/anon/{AnonService,AnonOptions,AnonMapping}.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/AnonCommand.java`
- Create: `knife-cli/src/main/resources/schemas/anon.result.schema.json`
- Test: `knife-core/src/test/java/io/dcmknife/core/anon/AnonServiceTest.java`, `knife-cli/src/test/java/io/dcmknife/cli/AnonCommandTest.java`

**Interfaces:**
- Consumes: `BatchSummary`、`EventSink`、`DicomFiles`、`FileWriteSupport`、`PathNames`。
- Produces:
  - `record AnonOptions(Path outputDir, boolean keepUids, String patientNamePattern /*默认 "ANON^{n}"*/, String patientIdPattern /*默认 "ANON{n}"*/, boolean keepPrivate, Path mappingFile /*null 表示使用默认位置*/)`
    - 模式中的 `{n}` 表示按原 PatientID 首次出现的顺序递增编号，从 1 开始，补零到 6 位。
  - `AnonService(AppPaths).run(List<Path> inputs, AnonOptions, EventSink) -> AnonResult`
    - `record AnonResult(BatchSummary summary, Path mappingFile)`
  - `AnonMapping`：
    - `record(String field, String original, String replacement)`，同一组值去重；
    - 输出为 CSV，带 UTF-8 BOM，方便 Excel 正确打开中文；表头为 `field,original,replacement`；
    - 默认位置：`data/anon/<yyyyMMdd-HHmmss>-mapping.csv`。

- [x] **Step 1: 编写失败的测试**

```java
@Test void consistentUidRemapKeepsHierarchy(@TempDir Path d) {
  // 2 个文件：同一检查，不同序列
  var r = service.run(List.of(in), new AnonOptions(d.resolve("out"), false, null, null, false, null), EventSink.NOOP);
  var outs = listDicom(d.resolve("out"));
  assertThat(outs).extracting(a -> a.getString(Tag.StudyInstanceUID)).containsOnly(outs.get(0).getString(Tag.StudyInstanceUID))
      .doesNotContain(origStudyUid);
  assertThat(readFmi(outs.get(0)).getString(Tag.MediaStorageSOPInstanceUID)).isEqualTo(outs.get(0).getString(Tag.SOPInstanceUID));
}
@Test void samePatientSameReplacement() { /* 同一 PatientID 的两个文件 → 都变成 ANON^000001 / ANON000001；第二个病人 → 000002 */ }
@Test void outputFileNamesContainNoPhi(@TempDir Path d) {
  Path in = TestDicom.ct().patient("张三","P1").write(d.resolve("in/张三/张三_CT.dcm"));
  service.run(…);
  try (var s = Files.walk(d.resolve("out"))) { assertThat(s.map(Path::toString)).noneMatch(p -> p.contains("张三") || p.contains("P1")); }
  // 输出布局为 <out>/<新StudyUID>/<新SeriesUID>/<新SOPUID>.dcm
}
@Test void mappingCsvWrittenOutsideOutputDir() { … assertThat(r.mappingFile()).startsWith(paths.anon()); assertThat(readCsv(r.mappingFile()))
    .contains(List.of("PatientID","P1","ANON000001")); }
@Test void privateRemovedUnlessKept() { … }
@Test void dicomdirSkipped() { /* DICOMDIR → skipped, code=SKIPPED_DICOMDIR */ }   // Review Focus 4
@Test void keepUids() { … StudyInstanceUID 不变 … }
// AnonCommandTest
@Test void warnsMappingIsSensitive() { var r = h.run("anon", in, "-o", out, "--format","json");
  assertThat(r.stdoutJson().at("/warnings/0/code").asText()).isEqualTo("MAPPING_CONTAINS_PHI"); ContractAssertions.assertValid("anon", r.stdoutJson()); }
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am test -Dtest='AnonServiceTest,AnonCommandTest'`
  预期：FAIL。

- [x] **Step 3: 实现**

  每个文件按以下步骤处理：
  1. 记录原始值：PatientName、PatientID、AccessionNumber、Study/Series/SOP 三级 Instance UID。如果开了 `keepPrivate`，同时备份私有 tag。
  2. 调用 `new DeIdentifier(BasicApplicationConfidentialityProfile [, RetainUIDsOption])` 的 `deidentify(attrs)`。
  3. 新的 UID 直接读取 deidentify 之后的值。映射表中的 UID 替换值以 `DeIdentifier.remapUID(orig)` 为准，**测试中要断言两者一致**。
  4. 按命名模式回填 PatientName 和 PatientID。
  5. 如果开了 `keepPrivate`，恢复私有 tag。
  6. 重新生成文件元信息：`attrs.createFileMetaInformation(原传输语法)`。
  7. 写到 `<out>/<StudyUID>/<SeriesUID>/<SOPUID>.dcm`。

  其他要求：
  - 新增错误码 `SKIPPED_DICOMDIR(1)`。
  - 新增警告码 `MAPPING_CONTAINS_PHI`，message 为"映射表含原始患者信息，请妥善保管，不要随脱敏数据一起外发"。

- [x] **Step 4: 运行测试，确认通过**

  运行：与 Step 2 相同。
  预期：PASS。

- [x] **Step 5: 提交**

```bash
git add -A && git commit -m "feat: anon command (PS3.15 basic profile, consistent UID remap, mapping CSV)"
```

---

### Task 7: 协商诊断的核心逻辑（错误分类、中文解释、报告模型）

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/diag/{ErrorClassifier,RejectExplainer,StatusExplainer,StatusInfo,AssociationReport,ReportBuilder,InboundReportMonitor,PduLogCapture,DiagnosisStore}.java`
- Create: `knife-core/src/main/resources/io/dcmknife/core/diag/status-codes.tsv`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/text/DiagnosisTextView.java`
- Test: `knife-core/src/test/java/io/dcmknife/core/diag/{ErrorClassifierTest,RejectExplainerTest,StatusExplainerTest,ReportBuilderTest,DiagnosisStoreTest}.java`

**Interfaces:**
- Produces:
  - 追加到 `ErrorCode` 的值（退出码均为 1）：
    - 网络层：`CONNECTION_REFUSED`（端口不通）、`UNKNOWN_HOST`、`HOST_UNREACHABLE`、`CONNECT_TIMEOUT`、`ASSOCIATE_TIMEOUT`、`RESPONSE_TIMEOUT`、`PEER_CLOSED`（对方主动断开）。
    - 关联被拒：`ASSOC_REJECTED_CALLING_AE`、`ASSOC_REJECTED_CALLED_AE`、`ASSOC_REJECTED_APP_CONTEXT`、`ASSOC_REJECTED_PROTOCOL_VERSION`、`ASSOC_REJECTED_CONGESTION`、`ASSOC_REJECTED_LOCAL_LIMIT`、`ASSOC_REJECTED_NO_REASON`。
    - 其他：`ASSOC_ABORTED`、`NO_ACCEPTED_PRESENTATION_CONTEXT`、`DIMSE_FAILURE`、`PARTIAL_FAILURE`。
    - 每个值都要有具体的中文 message 和 hint，例如 `ASSOC_REJECTED_CALLED_AE` 的 hint 为"请核对对方 PACS 中配置的 AE Title，注意大小写和空格"。
  - `ErrorClassifier.classify(Throwable) -> KnifeError`，映射关系：

    | 异常 | 错误码 |
    |---|---|
    | `AAssociateRJ` | 交给 `RejectExplainer` 处理 |
    | `AAbort` | `ASSOC_ABORTED`，detail 中带上来源和原因 |
    | `ConnectException` | `CONNECTION_REFUSED` |
    | `UnknownHostException` | `UNKNOWN_HOST` |
    | `NoRouteToHostException` | `HOST_UNREACHABLE` |
    | `SocketTimeoutException`（发生在连接阶段） | `CONNECT_TIMEOUT` |
    | 消息含 "Timeout for receiving A-ASSOCIATE-AC" 的 `IOException` | `ASSOCIATE_TIMEOUT` |
    | 消息含 "response" 的超时异常 | `RESPONSE_TIMEOUT` |
    | `EOFException`，或 `SocketException` 且消息为 "Connection reset" | `PEER_CLOSED` |
    | 其他 | `INTERNAL_ERROR`，detail 中带上异常类型名 |

  - `RejectExplainer.explain(AAssociateRJ) -> KnifeError`：按 source 和 reason 映射到上面的 `ASSOC_REJECTED_*`。message 中注明 permanent 或 transient。
  - `StatusExplainer.explain(int status) -> StatusInfo`
    - `record StatusInfo(String hex /*"0xA700"*/, Category category, String messageZh, String hintZh)`，`Category` 取值为 `SUCCESS`、`PENDING`、`CANCEL`、`WARNING`、`FAILURE`。
    - 先在 `status-codes.tsv` 中查精确匹配。没有精确匹配时，按区间兜底：
      - `0xA7xx`：存储空间不足
      - `0xA9xx`：数据集与 SOP 类不匹配
      - `0xCxxx`：无法处理
      - `0xBxxx`：警告
      - `0xFF00`、`0xFF01`：处理中（PENDING）
      - `0xFE00`：已取消
      - `0x0000`：成功
    - tsv 至少包含以下状态码：`0000, 0001, 0105, 0106, 0110, 0111, 0117, 0122, 0124, 0211, 0212, 0213, A700, A701, A702, A801, A900, B000, B006, B007, C000, FE00, FF00, FF01`。
    - **A801 的说明为"移动目标 AE 未知：对方 PACS 中没有配置该目标 AE"。**
  - `AssociationReport`（record）：
    - `String id`（UUID）、`Direction direction`（取值 `OUTBOUND`、`INBOUND`）、`Instant startedAt`
    - `Endpoint local`、`Endpoint remote`，其中 `Endpoint(aet, host, port)`
    - `Integer proposedMaxPdu`、`Integer acceptedMaxPdu`、`String remoteImplClassUid`、`String remoteImplVersionName`
    - `List<PcRow> presentationContexts`，其中 `PcRow(int pcid, String abstractSyntax, String abstractSyntaxName, List<String> proposedTs, String result, String acceptedTs, String explanationZh)`。`result` 取值为 `ACCEPTED`、`USER_REJECTION`、`NO_REASON`、`ABSTRACT_SYNTAX_NOT_SUPPORTED`、`TRANSFER_SYNTAX_NOT_SUPPORTED`。
    - `Outcome outcome`，取值为 `ESTABLISHED`、`REJECTED`、`ABORTED`、`FAILED`
    - `KnifeError error`
    - `Timings timings`，即 `Timings(Long connectMs, Long negotiateMs, Long operationMs, Long releaseMs, long totalMs)`
    - `List<String> pduLog`
  - `ReportBuilder`：
    - 静态构造：`outbound(Endpoint local, Endpoint remote, AAssociateRQ rq)`、`inbound(Association as)`；
    - 状态记录：`connected()`、`negotiated(AAssociateAC ac)`、`operationDone()`、`released()`、`failed(Throwable t)`；
    - 产出：`build() -> AssociationReport`。
    - `failed` 内部调用 `ErrorClassifier`。被拒时，PC 表的 result 一律记为 `NOT_NEGOTIATED`。
  - `InboundReportMonitor implements AssociationMonitor`：在 onAccepted、onRejected、onFailed 时构造报告，并通过 `as.addAssociationListener` 在 onClose 时把报告收尾，然后回调 `Consumer<AssociationReport>`。
  - `PduLogCapture`：一个 logback appender，挂在 `org.dcm4che3.net` 下，级别 DEBUG。
    - `start(String associationName)` 开始收集，`stop() -> List<String>` 结束并返回日志；
    - 只收集消息以关联名（即 `as.toString()`）开头的日志行。
  - `DiagnosisStore(AppPaths).save(AssociationReport) -> Path`：保存到 `logs/diagnosis/<yyyyMMdd>/<HHmmss>-<id8>.json`。
  - `DiagnosisTextView.render(AssociationReport, PrintStream)`：渲染成中文文本，包括以下几部分：
    - 双方信息；
    - PC 对照表，每行一个 PC，被拒的行前面标 `✗`；
    - 原因和建议；
    - 各阶段耗时。

    对 Wireshark 的提示只在 `ASSOC_ABORTED` 和 `PEER_CLOSED` 两种情况下输出，文字为："如需原始字节，请用 Wireshark 抓包，过滤器 `tcp.port==<端口>`，协议选 DICOM"。

- [x] **Step 1: 编写失败的测试**

```java
@Test void calledAeRejected() { var e = RejectExplainer.explain(new AAssociateRJ(1, 1, AAssociateRJ.REASON_CALLED_AET_NOT_RECOGNIZED));
  assertThat(e.code()).isEqualTo("ASSOC_REJECTED_CALLED_AE"); assertThat(e.hint()).contains("AE Title"); }
@Test void connectRefused() { assertThat(ErrorClassifier.classify(new ConnectException("Connection refused")).code()).isEqualTo("CONNECTION_REFUSED"); }
@Test void peerReset() { assertThat(ErrorClassifier.classify(new SocketException("Connection reset")).code()).isEqualTo("PEER_CLOSED"); }
@Test void statusA801() { var s = StatusExplainer.explain(0xA801); assertThat(s.category()).isEqualTo(Category.FAILURE); assertThat(s.messageZh()).contains("目标 AE"); }
@Test void statusRangeFallback() { assertThat(StatusExplainer.explain(0xA7FE).messageZh()).contains("存储空间"); assertThat(StatusExplainer.explain(0xC123).category()).isEqualTo(Category.FAILURE); }
@Test void everyErrorCodeHasChineseMessageAndHint() { for (ErrorCode c : ErrorCode.values()) {
  assertThat(c.message()).as(c.name()).matches(".*\\p{IsHan}.*"); assertThat(c.hint()).as(c.name()).isNotBlank(); } }
@Test void reportMarksRejectedPcs() { /* 构造 RQ，含 CT 和 MR 两个 PC；AC 接受 CT、拒绝 MR（abstract syntax not supported）
   → rows[1].result == "ABSTRACT_SYNTAX_NOT_SUPPORTED"，explanationZh 包含 "不支持该 SOP 类" */ }
@Test void storeWritesDatedJson(@TempDir Path t) { … assertThat(path.getParent().getFileName().toString()).matches("\\d{8}"); }
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-core test -Dtest='ErrorClassifierTest,RejectExplainerTest,StatusExplainerTest,ReportBuilderTest,DiagnosisStoreTest'`
  预期：FAIL。

- [x] **Step 3: 实现上述类型和 `status-codes.tsv`**

  tsv 文件的列为：`hex`、`category`、`messageZh`、`hintZh`。

- [x] **Step 4: 运行测试，确认通过**

  运行：与 Step 2 相同。
  预期：PASS。

- [x] **Step 5: 提交**

```bash
git add -A && git commit -m "feat: association diagnosis model, error classification and Chinese explanations"
```

---

### Task 8: SCU 连接器与 `echo`

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/net/{Timeouts,ScuConnector,Connected,AssociationFailure}.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/scu/EchoService.java`
- Create: `knife-core/src/test/java/io/dcmknife/testing/TestScp.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/{EchoCommand,NetworkOptions}.java`
- Create: `knife-cli/src/main/resources/schemas/echo.result.schema.json`
- Test: `knife-core/src/test/java/io/dcmknife/core/scu/EchoServiceIT.java`, `knife-cli/src/test/java/io/dcmknife/cli/EchoCommandTest.java`

**Interfaces:**
- Consumes: `Node`、`NodeResolver`（Task 2）；`ReportBuilder`、`DiagnosisStore`、`PduLogCapture`、`ErrorClassifier`（Task 7）。
- Produces:
  - `record Timeouts(int connectMs, int associateMs, int responseMs, int retrieveMs, int releaseMs)`，默认值依次为 `5000, 10000, 30000, 600000, 5000`。
  - `ScuConnector(String callingAet, Timeouts t, boolean verbose, DiagnosisStore store /*可为 null*/) implements AutoCloseable`
    - `Connected connect(Node remote, AAssociateRQ rq) throws AssociationFailure`
    - 内部为每个 connector 创建 `Device("dcmknife-scu")`，带一个 `ApplicationEntity(callingAet)` 和一个 `Connection`。Timeouts 映射到 dcm4che 的设置：
      - `connectMs` → `setConnectTimeout`
      - `associateMs` → `setAcceptTimeout`
      - `responseMs` → `setResponseTimeout`
      - `retrieveMs` → `setRetrieveTimeout`
      - `releaseMs` → `setReleaseTimeout`
    - 设置 executor 和 scheduled executor。
    - 可选方法 `registerScpService(DicomService)`：供 C-GET 在同一关联上接收 C-STORE（Task 13 使用）。
  - `Connected implements AutoCloseable`：提供 `Association as()` 和 `ReportBuilder report()`。
    - `close()` 的行为：如果关联还在，先 release，再记录 `released()`，最后保存报告；**无论成功还是失败，都要保存报告**。
    - `AssociationReport finish()`：返回已经收尾的报告。
  - `AssociationFailure extends Exception`：提供 `AssociationReport report()` 和 `KnifeError error()`。
  - `EchoService.echo(ScuConnector c, Node n) -> EchoResult`
    - `record EchoResult(boolean ok, StatusInfo status, AssociationReport report, KnifeError error)`
  - `TestScp`（测试用的进程内 SCP）：
    - 用法：`TestScp.start(String aet) -> TestScp`，然后链式配置：`.withEcho()`、`.withService(DicomService)`、`.rejectCallingAe(String…)`。
    - 访问器：`port()`、`aet()`。
    - 实现 `AutoCloseable`，绑定在 `127.0.0.1` 的空闲端口上。
  - `NetworkOptions`：picocli mixin，提供 `--calling-ae`、`--connect-timeout <秒>`、`--response-timeout <秒>`。

- [x] **Step 1: 编写失败的集成测试**

```java
@Test void echoOk() { try (var scp = TestScp.start("ECHOSCP").withEcho(); var c = connector()) {
  var r = new EchoService().echo(c, node("ECHOSCP", scp.port()));
  assertThat(r.ok()).isTrue(); assertThat(r.report().outcome()).isEqualTo(Outcome.ESTABLISHED);
  assertThat(r.report().presentationContexts().get(0).result()).isEqualTo("ACCEPTED");
  assertThat(r.report().timings().totalMs()).isPositive(); } }
@Test void wrongCalledAe() { … node("WRONG", scp.port()) … assertThat(r.error().code()).isEqualTo("ASSOC_REJECTED_CALLED_AE"); }
@Test void closedPort() { … node("X", freePortNobodyListens()) … assertThat(r.error().code()).isEqualTo("CONNECTION_REFUSED"); }
@Test void reportSavedEvenOnFailure(@TempDir Path t) { … assertThat(listJson(paths.diagnosis())).hasSize(1); }
@Test void verboseCollectsPduLog() { … connector(verbose=true) … assertThat(r.report().pduLog()).anyMatch(l -> l.contains("A-ASSOCIATE-RQ")); }
// EchoCommandTest
@Test void echoAdHocJson() { var r = h.run("echo", "ECHOSCP@127.0.0.1:"+scp.port(), "--format","json");
  assertThat(r.exitCode()).isZero(); assertThat(r.stdoutJson().at("/diagnosis/outcome").asText()).isEqualTo("ESTABLISHED");
  ContractAssertions.assertValid("echo", r.stdoutJson()); }
@Test void rejectedExit1AndTextShowsHint() { var r = h.run("echo", "WRONG@127.0.0.1:"+scp.port());
  assertThat(r.exitCode()).isEqualTo(1); assertThat(r.stdout()).contains("AE Title").contains("建议"); }
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am verify -Dit.test=EchoServiceIT -Dtest=EchoCommandTest`
  预期：FAIL。

  需要在 failsafe 插件中配置 `*IT` 测试，并在根 pom 中启用。

- [x] **Step 3: 实现上述类型和 `echo <node>` 命令**
  - C-ECHO 只提议一个 PC：Verification SOP 类，传输语法为隐式小端。
  - 输出的外层 JSON 中，`diagnosis` 字段填 AssociationReport。

- [x] **Step 4: 运行测试，确认通过**

  运行：与 Step 2 相同。
  预期：PASS。

- [x] **Step 5: 提交**

```bash
git add -A && git commit -m "feat: SCU connector with diagnosis capture and echo command"
```

---

### Task 9: Storage SCP（`scp store`）

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/scp/{ReceivedFileWriter,StorageScp,StorageScpOptions,ScpRunner,ScpExitCondition,ScpSummary,FirewallAdvisor,Startable}.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/ScpCommand.java`（含子命令 `store`，Task 11 再加 `mwl`）
- Create: `knife-cli/src/main/resources/schemas/{scp.result,scp.events}.schema.json`
- Test: `knife-core/src/test/java/io/dcmknife/core/scp/{StorageScpIT,ReceivedFileWriterTest,FirewallAdvisorTest,ScpExitConditionTest}.java`, `knife-cli/src/test/java/io/dcmknife/cli/ScpStoreCommandTest.java`

**Interfaces:**
- Consumes: `InboundReportMonitor`、`DiagnosisStore`、`StatusExplainer`（Task 7）；`PathNames`、`FileWriteSupport`（Task 3）。
- Produces:
  - `ReceivedFileWriter(Path root).write(Attributes fmi, PDVInputStream data /*或 Attributes ds*/, String patientId, String studyUid, String seriesUid, String sopUid) -> Written`
    - `record Written(Path path, boolean duplicate)`
    - 存放路径为 `<root>/<safe(PatientID 或 "_NO_PATIENT_ID_")>/<StudyUID>/<SeriesUID>/<SOPUID>.dcm`。先写 `.part`，再原子地 rename。
    - 实现时，`PDVInputStream.readDataset(ts)` 读出数据集后，用 `DicomOutputStream` 和 fmi 写入文件。
  - `record StorageScpOptions(String aet, String bindHost /*默认 0.0.0.0*/, int port, Path dir, Set<String> acceptCallingAets /*空集表示接受任意*/, Set<String> sopClasses /*空集表示全部*/, Set<String> transferSyntaxes /*空集表示全部*/, Integer respondStatus /*null 表示正常处理*/)`
  - `interface Startable { void start(); void stop(); ScpSummary summary(); }`：StorageScp 和 MwlScp 都实现它。
  - `StorageScp implements Startable`：
    - 构造：`StorageScp(StorageScpOptions, EventSink, DiagnosisStore)`
    - 方法：`start()`（端口被占用时抛出 `KnifeException(PORT_IN_USE)`，这是新增的错误码，退出码为 2）、`stop()`、`ScpSummary summary()`
  - `ScpRunner.runUntil(List<Startable> scps, ScpExitCondition cond, EventSink events) -> ScpSummary`
    - 阻塞执行，直到满足退出条件或收到中断，然后停止所有服务端。
    - 支持多个服务端，同时供 `scp mwl` 使用。
  - `ScpExitCondition(Integer maxFiles, Integer maxAssociations, Duration idleTimeout, Duration duration)`
    - 调用 `onFileStored()`、`onAssociationClosed()` 更新计数；`Optional<String> reached(Instant now)` 返回已满足的退出原因。
    - 退出原因取值：`MAX_FILES`、`MAX_ASSOCIATIONS`、`IDLE_TIMEOUT`、`DURATION`、`INTERRUPTED`。
  - `record ScpSummary(String aet, int port, int associations, int filesStored, int failures, long durationMs, String exitReason, List<KnifeWarning> warnings)`
  - 事件：
    - `scp_started`：`{aet, host, port, dir}`
    - `association`：`{report}`
    - `file_stored`：`{path, sopClassUid, sopInstanceUid, transferSyntaxUid, callingAet, patientId, duplicate}`
    - `store_failed`：`{sopInstanceUid, status, messageZh}`
    - `warning`：`{code, message, hint}`
  - `FirewallAdvisor`：
    - `check(String javaExe, int port, Function<String,String> regQuery) -> Optional<KnifeWarning>`，仅在 Windows 上执行。
    - `parseProfilesEnabled(String regOutput)`
    - `parseRules(String regOutput) -> List<Rule>`

- [x] **Step 1: 编写失败的测试**

```java
// StorageScpIT（用 dcm4che 的 Association.cstore 直接对 SCP 发送）
@Test void storesIntoPatientStudySeriesLayout(@TempDir Path t) {
  scp.start(); sendFile(scp, TestDicom.ct().patient("张三","P/1").write(t.resolve("a.dcm")));
  assertThat(t.resolve("recv/P_1/" + study + "/" + series + "/" + sop + ".dcm")).exists();
  assertThat(events).anySatisfy(e -> assertThat(e.event()).isEqualTo("file_stored"));
}
@Test void respondStatusA700DoesNotStore() { … respondStatus=0xA700 … assertThat(rspStatus).isEqualTo(0xA700); assertThat(recvDir).isEmptyDirectory(); }
@Test void calledAeMismatchRejected() { /* 用 called=OTHER 连接 → 被拒；收到的 association 事件中 outcome 为 REJECTED */ }
@Test void callingAeNotInAllowListRejected() { … ASSOC_REJECTED_CALLING_AE … }
@Test void portInUse() { try (var s = new ServerSocket(0)) { assertThatThrownBy(() -> scpOn(s.getLocalPort()).start())
    .extracting("code").isEqualTo(ErrorCode.PORT_IN_USE); } }
@Test void duplicateFlagged() { /* 同一个 SOP 发两次 → 第二个 file_stored 事件的 duplicate=true */ }
// ScpExitConditionTest
@Test void maxFiles() { var c = new ScpExitCondition(2,null,null,null); c.onFileStored(); c.onFileStored();
  assertThat(c.reached(Instant.now())).contains("MAX_FILES"); }
@Test void idle() { … idleTimeout=1s，最后一次活动在 2 秒前 → "IDLE_TIMEOUT" }
// FirewallAdvisorTest（使用 reg query 输出的样例字符串）
@Test void enabledWithoutRuleWarns() { assertThat(FirewallAdvisor.check("C:\\dk\\runtime\\bin\\java.exe", 11112, fakeReg(ENABLED, NO_RULES)))
   .get().extracting(KnifeWarning::code).isEqualTo("FIREWALL_MAY_BLOCK"); }
@Test void allowRuleForPortSuppresses() { … "v2.30|Action=Allow|Active=TRUE|Dir=In|Protocol=6|LPort=11112|Name=x|" … isEmpty(); }
@Test void allowRuleForProgramSuppresses() { … "App=C:\\dk\\runtime\\bin\\java.exe" … isEmpty(); }
@Test void disabledFirewallNoWarning() { … }
// ScpStoreCommandTest
@Test void jsonlEventsAndExitOnMaxFiles() {
  var proc = h.runAsync("scp","store","--port","0","--max-files","1","--format","jsonl","--dir", recv);
  int port = proc.awaitEvent("scp_started").path("port").asInt();      // --port 0 表示由系统分配端口，实际端口通过事件回报
  sendFile(port, f);
  var r = proc.await(Duration.ofSeconds(20));
  assertThat(r.exitCode()).isZero(); var last = r.lastJsonLine();
  assertThat(last.at("/result/exitReason").asText()).isEqualTo("MAX_FILES");
  ContractAssertions.assertValid("scp", last);
}
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am verify -Dit.test=StorageScpIT -Dtest='ReceivedFileWriterTest,FirewallAdvisorTest,ScpExitConditionTest,ScpStoreCommandTest'`
  预期：FAIL。

- [x] **Step 3: 实现**
  - **StorageScp**：
    - 继承 `BasicCStoreSCP` 并重写 `store(...)`；注册 `BasicCEchoSCP`。
    - 默认 TransferCapability 为 `("*", "*", SCP)`，表示接受所有 SOP 类和传输语法。
    - AE 设置 `setAcceptedCallingAETitles` 后，dcm4che 会自动拒绝不在列表中的 calling AE。
    - 连接统计和诊断报告通过 `Device.setAssociationMonitor(new InboundReportMonitor(...))` 获取。
  - **FirewallAdvisor**：
    - 通过 `reg query "HKLM\SYSTEM\CurrentControlSet\Services\SharedAccess\Parameters\FirewallPolicy\<Domain|Standard|Public>Profile" /v EnableFirewall` 检查防火墙是否开启；
    - 通过 `reg query ...\FirewallPolicy\FirewallRules` 读取规则。
    - 选用注册表而不是 netsh，是因为注册表的输出不随系统语言变化。
    - 匹配条件：`Active=TRUE`、`Dir=In`、`Action=Allow`，同时 LPort 包含当前端口、或没有限定端口、或 App 与 javaExe 一致（不区分大小写）。
    - 警告文字中要给出管理员放行命令：`netsh advfirewall firewall add rule name="dcmknife <端口>" dir=in action=allow protocol=TCP localport=<端口>`，并建议改用远程模式。
  - **命令** `scp store`：
    - 参数：`[--aet DCMKNIFE] [--port <Settings.storeScpPort>] [--bind 0.0.0.0] [--dir <received>] [--accept-calling AE]... [--accept-sop-class UID]... [--accept-ts UID]... [--respond-status 0xA700] [--max-files N] [--max-associations N] [--idle-timeout 秒] [--duration 秒]`。
    - Ctrl+C 通过 shutdown hook 处理：输出汇总，exitReason 记为 `INTERRUPTED`。
    - text 模式下，每收到一张图输出一行中文。

- [x] **Step 4: 运行测试，确认通过**

  运行：与 Step 2 相同。
  预期：PASS。

- [x] **Step 5: 提交**

```bash
git add -A && git commit -m "feat: storage SCP simulator with auto-exit, events and firewall advisor"
```

---

### Task 10: `store` 批量发送

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/scu/{StoreScanner,StoreItem,StorePlanner,StoreBatch,StoreService,StoreRequest,JobStore,Job,NodeSummary}.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/StoreCommand.java`, `knife-cli/src/main/java/io/dcmknife/cli/text/StoreTextView.java`
- Create: `knife-cli/src/main/resources/schemas/{store.result,store.events}.schema.json`
- Test: `knife-core/src/test/java/io/dcmknife/core/scu/{StorePlannerTest,JobStoreTest,StoreServiceIT,StoreScaleIT}.java`, `knife-cli/src/test/java/io/dcmknife/cli/StoreCommandTest.java`

**Interfaces:**
- Consumes: `ScuConnector`、`Connected`（Task 8）；`DicomFiles.probe`（Task 3）；`ProductionGuard`、`NodeResolver`（Task 2）；`StatusExplainer`、`ErrorClassifier`（Task 7）；`StorageScp`（Task 9，测试中作为接收端）。
- Produces:
  - `record StoreItem(Path path, String sopClassUid, String sopInstanceUid, String transferSyntaxUid, long size)`
  - `StoreScanner.scan(List<Path> inputs, EventSink) -> ScanResult`
    - `record ScanResult(List<StoreItem> items, List<FileFailure> skipped)`
    - 非 DICOM 文件记为 `NOT_DICOM`，DICOMDIR 记为 `SKIPPED_DICOMDIR`，两者都放进 skipped。
  - `StorePlanner.plan(List<StoreItem>, int parallel) -> List<List<StoreBatch>>`：外层列表按 worker 划分。
    - `record StoreBatch(List<PresentationContext> pcs, List<StoreItem> items)`
    - PC 的构造规则：
      - 每个唯一的 `(sopClass, ts)` 对应一个 PC；
      - 如果 ts 是未压缩的（显式小端、隐式小端、显式大端），这个 PC 同时提议 `[ts, ExplicitVRLittleEndian, ImplicitVRLittleEndian]` 三种语法（去重），以便对方不支持原语法时可以协商到其他语法；
      - 每个批次最多 128 个 PC，超出时切分成新批次；
      - items 先按 `(sopClass, ts)` 排序，再分给 parallel 个 worker，每个 worker 内部再切批次。
  - `record NodeSummary(String name, String aet, String host, int port, boolean production)`，静态方法 `of(Node)`。
  - `record Job(String jobId, NodeSummary node, List<Path> inputs, Instant createdAt)`
  - `JobStore(AppPaths)`：
    - 方法：
      - `create(String nodeLabel, List<Path> inputs) -> Job`
      - `append(Job, ItemResult)`
      - `load(String jobId) -> Job`（找不到时报 `JOB_NOT_FOUND(2)`）
      - `Set<Path> completedPaths(Job)`：返回最近一次结果为 SUCCESS 或 WARNING 的路径
    - 文件布局：
      - `data/jobs/<jobId>/job.json` 存放 `{jobId, node:{name,aet,host,port}, inputs, createdAt}`；
      - `data/jobs/<jobId>/items.jsonl` 每行一条结果，追加写入并立即 flush；
      - jobId 的格式为 `yyyyMMdd-HHmmss-xxxx`，xxxx 是 4 位十六进制随机数。
  - `record ItemResult(String path, String sopInstanceUid, String result /*SUCCESS|WARNING|FAILED|NOT_SENT|SKIPPED*/, String status /*hex，可为 null*/, String code, String message)`
  - `record StoreRequest(Node node, List<Path> inputs, int parallel /*默认 1*/, String resumeJobId, String confirmProduction)`
  - `StoreService(AppPaths, ScuConnectorFactory).run(StoreRequest, EventSink) -> StoreResult`
    - `record StoreResult(String jobId, NodeSummary node, int total, int succeeded, int warnings, int failed, int notSent, int skipped, List<ItemResult> failures /*最多 100 条*/, List<AssociationReport> associations, long durationMs)`
    - `interface ScuConnectorFactory { ScuConnector create(); }`：每个 worker 创建一个自己的 connector。
  - 事件：`file_result`（data 为 ItemResult）、`progress`（`{done,total,failed}`）、`association`（`{report}`）。

- [x] **Step 1: 编写失败的测试**

```java
// StorePlannerTest
@Test void groupsPcsAndSplitsOver128() { var items = itemsWithDistinctSopClasses(200);
  var plan = StorePlanner.plan(items, 1);
  assertThat(plan.get(0)).hasSize(2); assertThat(plan.get(0)).allSatisfy(b -> assertThat(b.pcs()).hasSizeLessThanOrEqualTo(128)); }
@Test void uncompressedProposesFallbacks() { var pc = StorePlanner.plan(List.of(item(CT, UID.ExplicitVRLittleEndian)),1).get(0).get(0).pcs().get(0);
  assertThat(pc.getTransferSyntaxes()).containsExactly(UID.ExplicitVRLittleEndian, UID.ImplicitVRLittleEndian); }
@Test void compressedOnlyItself() { … JPEGBaseline8Bit → containsExactly(JPEGBaseline8Bit) }
@Test void parallelSplitsWorkers() { assertThat(StorePlanner.plan(items(10), 3)).hasSize(3); }
// StoreServiceIT（接收端为进程内的 StorageScp）
@Test void sendsDirectoryWithMixedFiles(@TempDir Path t) {                               // Review Focus 3、4
  Path dir = t.resolve("影像 数据"); write 5 CT + readme.txt + DICOMDIR into dir;
  var r = service.run(req(node, dir), events);
  assertThat(r.succeeded()).isEqualTo(5); assertThat(r.skipped()).isEqualTo(2); assertThat(r.failed()).isZero();
  assertThat(countFiles(recv)).isEqualTo(5);
}
@Test void failureStatusReportedPerFile() { /* SCP 设 respondStatus=0xA700 → failed=5；failures[0].status="0xA700"，message 包含 "存储空间" */ }
@Test void peerAbortMidBatchMarksRestNotSentAndResumeCompletes() {                 // Review Focus 5
  // TestScp 中的存储服务在收到第 3 个文件后调用 as.abort()
  var r1 = service.run(req(node, dir10), events);
  assertThat(r1.succeeded()).isEqualTo(3 /* 若中止前已收到第 3 个文件的 RSP，则为 2 或 3 */);
  assertThat(r1.notSent() + r1.failed()).isEqualTo(10 - r1.succeeded());
  // 换成正常的 SCP 后执行续传
  var r2 = service.run(resumeReq(r1.jobId()), events);
  assertThat(r2.total()).isEqualTo(10 - r1.succeeded()); assertThat(r2.failed() + r2.notSent()).isZero();
}
@Test void productionNodeNeedsConfirmEvenViaAdHocAddress() {                         // Review Focus 1
  nodes.add(prod("prod-pacs", "127.0.0.1", scp.port()));
  var n = resolver.resolve(NodeRef.parse("X@127.0.0.1:" + scp.port()));
  assertThatThrownBy(() -> service.run(new StoreRequest(n, inputs, 1, null, null), events))
    .extracting("code").isEqualTo(ErrorCode.CONFIRMATION_REQUIRED);
  assertThat(service.run(new StoreRequest(n, inputs, 1, null, "prod-pacs"), events).succeeded()).isPositive();
}
@Test void transcodesUncompressedWhenPeerAcceptsOnlyImplicit() { /* SCP 只接受隐式小端；文件是显式小端 → 成功，且接收到的文件为隐式小端 */ }
// StoreScaleIT  @Tag("scale")
@Test void hundredThousandFilesWithResume() { /* 生成 100,000 个 TestDicom 文件；以 -Xmx256m 运行；断言 succeeded==100000；
  先在 50,000 处中止，再续传，最终 notSent==0 */ }
// StoreCommandTest
@Test void jsonlLastLineIsResultAndContract() { … ContractAssertions.assertValid("store", last); }
@Test void partialFailureExit1() { … assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("PARTIAL_FAILURE"); assertThat(r.exitCode()).isEqualTo(1); }
@Test void resumeUnknownJob() { … "JOB_NOT_FOUND" … exit 2 }
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am verify -Dit.test=StoreServiceIT -Dtest='StorePlannerTest,JobStoreTest,StoreCommandTest'`
  预期：FAIL。

- [x] **Step 3: 实现**

  每个 worker 依次处理自己的批次，每个批次的流程如下：
  1. 打开一个关联。
  2. 连接失败时，把这个批次的所有文件记为 `FAILED`，`code` 取自关联报告中的错误码；同时把同一 worker 后续批次的文件记为 `NOT_SENT`。
  3. 逐个文件发送：
     - 选 PC：在 AC 中找 abstract syntax 匹配、并且接受了文件原传输语法的 PC，用 `InputStreamDataWriter` 直接流式发送文件；
     - 如果只接受了另一种未压缩语法，就完整读取数据集，再用 `DataWriterAdapter` 按协商出的语法编码发送；
     - 如果没有任何可用的 PC，这个文件记为 `FAILED`，code 为 `NO_ACCEPTED_PRESENTATION_CONTEXT`。
  4. 状态码按 `StatusExplainer` 的分类记为 SUCCESS、WARNING 或 FAILED。
  5. 关联中途异常时，当前文件记为 FAILED，code 由 `ErrorClassifier` 给出；**该 worker 剩余的文件全部记为 `NOT_SENT`**。
  6. 每个文件的结果都立即 append 到 JobStore。

  续传时：
  - 重新扫描该任务最初的 inputs；
  - 去掉 `completedPaths` 中的文件；
  - 节点默认沿用 job.json 中的记录；如果命令行同时指定了节点，以命令行为准。

  命令格式：`store <node> <inputs...> [--parallel N] [--resume <jobId>] [--confirm-production <name>]`。使用 `--resume` 时，`<inputs>` 可以省略。

  执行顺序：
  1. 先调用 `ProductionGuard.check`；
  2. 再扫描文件；
  3. 只有当 `failed + notSent > 0` 时，返回 `PARTIAL_FAILURE`。

- [x] **Step 4: 运行测试，确认通过；再手动跑一次规模测试**

  运行：`mvn -q -pl knife-cli -am verify -Dit.test=StoreServiceIT -Dtest='StorePlannerTest,JobStoreTest,StoreCommandTest'`
  预期：PASS。

  运行：`mvn -q -pl knife-core verify -Pscale -Dit.test=StoreScaleIT`
  预期：PASS。把耗时记录到提交说明中。

- [x] **Step 5: 提交**

```bash
git add -A && git commit -m "feat: batch store with PC planning, job log, resume, parallel and production guard"
```

---

### Task 11: MWL SCP（`scp mwl`）

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/mwl/{WorklistEntry,WorklistSource,MwlScp,MwlScpOptions}.java`
- Modify: `knife-cli/src/main/java/io/dcmknife/cli/commands/ScpCommand.java`：加入子命令 `mwl`
- Modify: `knife-cli/src/main/resources/schemas/scp.events.schema.json`：加入 `mwl_query` 事件
- Test: `knife-core/src/test/java/io/dcmknife/core/mwl/{WorklistSourceTest,MwlScpIT}.java`, `knife-cli/src/test/java/io/dcmknife/cli/ScpMwlCommandTest.java`

**Interfaces:**
- Consumes: `ScpRunner`、`ScpExitCondition`、`ScpSummary`、`InboundReportMonitor`、`FirewallAdvisor`（Task 9）；`AttributesJson`（Task 3）。
- Produces:
  - `record WorklistEntry(...)`，字段如下：
    - 患者：`patientName`、`patientId`、`patientBirthDate`、`patientSex`
    - 检查申请：`accessionNumber`、`requestedProcedureId`、`requestedProcedureDescription`、`studyInstanceUid`、`referringPhysicianName`
    - 预约步骤：`scheduledStationAet`、`modality`、`scheduledStartDate`、`scheduledStartTime`、`scheduledProcedureStepId`、`scheduledProcedureStepDescription`
    - 字符集：`specificCharacterSet`，默认为 `"ISO_IR 192"`
    - 方法：`toAttributes() -> Attributes`，其中 SPS 相关字段放进 `ScheduledProcedureStepSequence` 的项目中。
  - `WorklistSource(Path file)`：
    - 方法：`entries() -> List<Attributes>`。每次调用时检查文件的修改时间，有变化就重新加载。
    - 支持的格式：
      - `.json`：WorklistEntry 对象的数组；
      - `.csv`：UTF-8 编码，可以带 BOM，表头就是字段名。
    - 缺少 studyInstanceUid 的条目，用 `UIDUtils.createNameBasedUID((accessionNumber + patientId).getBytes(UTF_8))` 生成。这样同一条目每次生成的 UID 都相同。
    - 文件格式错误时报 `INVALID_ARGUMENT`，detail 中写明行号或位置。
    - 静态方法 `writeSample(Path)`：写入 3 条示例数据，包含中文姓名、CT、MR 和今天的日期。
  - `record MwlScpOptions(String aet, String bindHost, int port, Path dataFile, Set<String> acceptCallingAets)`
  - `MwlScp(MwlScpOptions, EventSink, DiagnosisStore) implements Startable`
    - 继承 `BasicCFindSCP(UID.ModalityWorklistInformationModelFind)`。
    - 重写 `calculateMatches`，返回一个 `BasicQueryTask` 子类，按以下规则匹配和组织响应：
      - 匹配：`entry.matches(keys, true /*PN 不区分大小写*/, false)`；
      - 响应内容：`rsp.addSelected(entry, keys)`，并补上 SpecificCharacterSet。
    - 每次查询发出事件 `mwl_query`：`{callingAet, keys: AttributesJson.toSimpleMap(keys), matches}`。

- [x] **Step 1: 编写失败的测试**

```java
// MwlScpIT（用 Association.cfind 直接查询）
@Test void modalityInSpsMatches() { keys with SPS item Modality=CT → 2 results (sample has 2 CT) }
@Test void wildcardName() { PatientName="张*" → 返回该患者 }
@Test void dateRange() { SPS StartDate="20261201-20261231" → 只返回日期落在区间内的条目 }
@Test void universalReturnsAll() { 空键 → 3 }
@Test void responseOnlyRequestedKeysAndCharset() { 只请求 PatientName 和 SPS.Modality → 响应中没有 AccessionNumber；SpecificCharacterSet=ISO_IR 192；中文姓名正确 }
@Test void reloadsWhenFileChanges() { 查询 → 修改文件（mtime 加 2 秒）→ 再次查询，看到新条目 }
// WorklistSourceTest
@Test void csvWithBom() { … }
@Test void malformedJsonPointsToLocation() { … error message contains "第" }
@Test void stableStudyUidWhenMissing() { 两次加载，studyInstanceUid 相同 }
// ScpMwlCommandTest
@Test void missingDataFileHintsInitSample() { var r = h.run("scp","mwl","--format","json");
  assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("FILE_NOT_FOUND");
  assertThat(r.stdoutJson().at("/error/hint").asText()).contains("--init-sample"); }
@Test void initSampleWritesAndExits() { h.run("scp","mwl","--init-sample","--format","json") → exit 0，并且 data/mwl/worklist.json 已存在 }
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am verify -Dit.test=MwlScpIT -Dtest='WorklistSourceTest,ScpMwlCommandTest'`
  预期：FAIL。

- [x] **Step 3: 实现**

  命令格式：`scp mwl [--aet DCMKNIFE] [--port <Settings.mwlScpPort>] [--data <file>] [--init-sample] [--accept-calling AE]...`，再加上与 `scp store` 相同的自动退出参数。

  如果 dcm4che 的 `Attributes.matches` 在通配符或日期区间的测试中表现不符合 DICOM 标准，就在 `mwl` 包内实现一个 `MwlMatcher`，只覆盖不达标的那部分匹配类型，其余仍沿用 `matches`。

- [x] **Step 4: 运行测试，确认通过**

  运行：与 Step 2 相同。
  预期：PASS。

- [x] **Step 5: 提交**

```bash
git add -A && git commit -m "feat: modality worklist SCP driven by JSON/CSV with hot reload"
```

---

### Task 12: `find` 查询

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/scu/{Level,FindService,FindRequest}.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/FindCommand.java`, `knife-cli/src/main/java/io/dcmknife/cli/text/FindTextView.java`
- Create: `knife-cli/src/main/resources/schemas/find.result.schema.json`
- Test: `knife-core/src/test/java/io/dcmknife/core/scu/FindServiceIT.java`, `knife-cli/src/test/java/io/dcmknife/cli/FindCommandTest.java`

**Interfaces:**
- Consumes: `ScuConnector`（Task 8）；`TagPath`、`AttributesJson`（Task 3）；`MwlScp`（Task 11，测试中作为查询对端）；`TestScp`（Task 8）。
- Produces:
  - `enum Level { PATIENT, STUDY, SERIES, IMAGE, MWL }`
  - `record FindRequest(Node node, Level level, Map<TagPath,String> keys, List<TagPath> returnKeys, String model /*"study-root"|"patient-root"|null*/, int maxResults /*默认 1000*/)`
  - `FindService.find(ScuConnector, FindRequest) -> FindResult`
    - `record FindResult(String level, String sopClassUid, int count, boolean truncated, List<Map<String,Object>> matches, StatusInfo finalStatus, AssociationReport report)`
  - SOP 类选择：
    - MWL：`ModalityWorklistInformationModelFind`；
    - PATIENT，或指定了 `model=patient-root`：`PatientRootQueryRetrieveInformationModelFind`；
    - 其他情况：`StudyRootQueryRetrieveInformationModelFind`。
    - 非 MWL 查询会自动设置 `QueryRetrieveLevel`。
  - 每个层级的默认返回键：

    | 层级 | 默认返回键 |
    |---|---|
    | PATIENT | PatientName, PatientID, PatientBirthDate, PatientSex, NumberOfPatientRelatedStudies |
    | STUDY | StudyInstanceUID, StudyDate, StudyTime, AccessionNumber, PatientName, PatientID, StudyID, StudyDescription, ModalitiesInStudy, NumberOfStudyRelatedInstances |
    | SERIES | StudyInstanceUID, SeriesInstanceUID, SeriesNumber, Modality, SeriesDescription, NumberOfSeriesRelatedInstances |
    | IMAGE | StudyInstanceUID, SeriesInstanceUID, SOPInstanceUID, SOPClassUID, InstanceNumber |
    | MWL | PatientName, PatientID, PatientBirthDate, PatientSex, AccessionNumber, RequestedProcedureID, RequestedProcedureDescription, StudyInstanceUID，以及 SPS 项目中的 Modality, ScheduledStationAETitle, ScheduledProcedureStepStartDate, ScheduledProcedureStepStartTime, ScheduledProcedureStepID, ScheduledProcedureStepDescription |

  - **MWL 键的自动归位**：MWL 查询时，如果 `-k` 指定的键属于 SPS 项目，自动放进 `ScheduledProcedureStepSequence[0]`，不需要用户写完整路径。这类键包括 Modality、ScheduledStationAETitle、ScheduledProcedureStepStartDate、ScheduledProcedureStepStartTime、ScheduledProcedureStepID、ScheduledPerformingPhysicianName。
  - **字符集**：只要有任何一个键值含非 ASCII 字符，就在查询中加上 `SpecificCharacterSet=ISO_IR 192`。

- [x] **Step 1: 编写失败的测试**

```java
@Test void mwlByModalityShortcut() { /* MwlScp 加载示例数据；keys: Modality=CT → count==2；matches[0] 中含 ScheduledProcedureStepSequence[0].Modality=="CT" */ }
@Test void mwlChineseNameKey() { PatientName="张*" → count==1；查询中的 SpecificCharacterSet 为 ISO_IR 192（在 MwlScp 的 mwl_query 事件里断言） }
@Test void studyLevelSetsQrLevel() { /* 用 TestScp 和一个记录请求的 BasicCFindSCP：断言收到的 QueryRetrieveLevel=="STUDY"，SOP 类为 StudyRoot */ }
@Test void maxResultsTruncatesAndCancels() { /* TestScp 返回 50 条，maxResults=10 → count==10，truncated==true */ }
@Test void failureStatusExplained() { /* TestScp 返回 0xC000 → finalStatus.category==FAILURE；CLI 中的错误码为 DIMSE_FAILURE */ }
// FindCommandTest
@Test void jsonContract() { … ContractAssertions.assertValid("find", j); }
@Test void textTableShowsChinese() { … contains("张三") }
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am verify -Dit.test=FindServiceIT -Dtest=FindCommandTest`
  预期：FAIL。

- [x] **Step 3: 实现**
  - 命令格式：`find <node> --level <L> [-k KEY=VAL]... [-r KEY]... [--model study-root|patient-root] [--max-results N]`。
  - 收到第 maxResults 条结果后，调用 `DimseRSPHandler.cancel(as)` 发送 C-CANCEL，并把 `truncated` 设为 true。
  - text 模式下，按返回键输出列对齐的表格。

- [x] **Step 4: 运行测试，确认通过**

  运行：与 Step 2 相同。
  预期：PASS。

- [x] **Step 5: 提交**

```bash
git add -A && git commit -m "feat: find command (patient/study/series/image/MWL) with key shortcuts and cancel"
```

---

### Task 13: `move` 与 `get`

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/scu/{RetrieveService,RetrieveRequest}.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/net/StorageSopClasses.java`
- Create: `knife-core/src/test/java/io/dcmknife/testing/TestRetrieveScp.java`
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/{MoveCommand,GetCommand}.java`
- Create: `knife-cli/src/main/resources/schemas/{move.result,get.result}.schema.json`
- Test: `knife-core/src/test/java/io/dcmknife/core/scu/RetrieveServiceIT.java`, `knife-cli/src/test/java/io/dcmknife/cli/RetrieveCommandTest.java`

**Interfaces:**
- Consumes:
  - Task 8：`ScuConnector`，其中 `registerScpService` 用于让 C-GET 在同一关联上接收 C-STORE；
  - Task 9：`ReceivedFileWriter`，C-GET 收到的文件用它落盘；`StorageScp`，作为 C-MOVE 的目标；
  - Task 12：`Level` 和 `TagPath` 的键处理方式；
  - Task 2：`ProductionGuard`，在执行 move 前检查。
- Produces:
  - `record RetrieveRequest(Node node, Level level /*STUDY|SERIES|IMAGE*/, Map<TagPath,String> keys, String destinationAet /*仅 move 使用*/, Path outputDir /*仅 get 使用*/, String confirmProduction, List<String> extraSopClasses)`
  - `RetrieveService.move(ScuConnector, RetrieveRequest) -> RetrieveResult`
  - `RetrieveService.get(ScuConnector, RetrieveRequest, EventSink) -> RetrieveResult`：每收到一个文件，发出一个 `file_stored` 事件。
  - `record RetrieveResult(int completed, int failed, int warning, int remaining, StatusInfo finalStatus, List<String> failedSopInstanceUids, List<String> storedFiles /*仅 get*/, AssociationReport report)`
  - `StorageSopClasses.DEFAULT`：C-GET 时提议的存储 SOP 类列表，带 SCP 角色选择（`RoleSelection(cuid, false, true)`）。
    - 包含以下 SOP 类：CT、Enhanced CT、MR、Enhanced MR、CR、DX（For Presentation 和 For Processing）、MG（For Presentation）、US、US Multi-frame、Secondary Capture、XA、RF、NM、PET、Grayscale Softcopy Presentation State、Basic Text SR、Enhanced SR、Comprehensive SR、Key Object Selection、Encapsulated PDF、VL Photographic。
    - 每个 SOP 类对应一个 PC，提议的传输语法为：显式小端、隐式小端、JPEG Baseline、JPEG Lossless SV1、JPEG 2000 Lossless、JPEG 2000、JPEG-LS Lossless、RLE。
    - `--sop-class UID` 参数可以追加 SOP 类。
    - Find PC 加上存储 PC 的总数不能超过 128，超过时报 `INVALID_ARGUMENT`。
  - `TestRetrieveScp`（测试用）：
    - 构造：`TestRetrieveScp.start(String aet, List<Path> files, Map<String,Node> moveDestinations)`
    - 基于 `BasicCMoveSCP` 和 `BasicCGetSCP`，用 `BasicRetrieveTask<InstanceLocator>` 实现，匹配时不看查询键，返回全部文件。
    - 目标 AE 不在 moveDestinations 中时，返回状态 0xA801。

- [x] **Step 1: 编写失败的测试**

```java
@Test void moveToOurStorageScp() { /* StorageScp(DEST)；TestRetrieveScp 带 3 个文件，目标映射 DEST→StorageScp 端口
  → completed==3；接收目录里有 3 个文件 */ }
@Test void moveUnknownDestinationExplained() { … dest="NOPE" → finalStatus.hex=="0xA801"，messageZh 包含 "目标 AE"；CLI 中的错误码为 DIMSE_FAILURE，hint 中提到 "目标 AE" }
@Test void getReceivesOnSameAssociation(@TempDir Path t) { … completed==3；storedFiles 有 3 个，且都在 outputDir 之下 }
@Test void getWithUnlistedSopClassFailsSubOp() { /* 文件为私有 SOP 类，且未通过 --sop-class 添加 → failed==1 */ }
@Test void moveToProductionNeedsConfirm() { … CONFIRMATION_REQUIRED … }
// RetrieveCommandTest
@Test void contracts() { ContractAssertions.assertValid("move", …); ContractAssertions.assertValid("get", …); }
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am verify -Dit.test=RetrieveServiceIT -Dtest=RetrieveCommandTest`
  预期：FAIL。

- [x] **Step 3: 实现**
  - 命令格式：
    - `move <node> --dest <AE> --level STUDY|SERIES|IMAGE -k KEY=VAL... [--confirm-production <n>]`
    - `get <node> --level … -k … [-o <dir, 默认 data/retrieved>] [--sop-class UID]...`
  - move 和 get 都使用 Study Root 模型。
  - 子操作计数取自最后一个响应中的这几个字段：`NumberOfCompletedSuboperations`、`NumberOfFailedSuboperations`、`NumberOfWarningSuboperations`、`NumberOfRemainingSuboperations`。

- [x] **Step 4: 运行测试，确认通过**

  运行：与 Step 2 相同。
  预期：PASS。

- [x] **Step 5: 提交**

```bash
git add -A && git commit -m "feat: move and get commands with sub-operation reporting"
```

---

### Task 14: `capabilities` 与 `schema` 命令，以及全量契约测试

**Files:**
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/{CapabilitiesCommand,SchemaCommand}.java`
- Create: `knife-cli/src/main/resources/schemas/{capabilities.result,schema.result}.schema.json`
- Test: `knife-cli/src/test/java/io/dcmknife/cli/{CapabilitiesCommandTest,AllCommandsContractTest}.java`

**Interfaces:**
- Consumes: picocli 的 `CommandSpec` 模型、`ErrorCode.values()`、classpath 下的 `schemas/`。
- Produces:
  - `capabilities` 的结果格式：

    ```
    {version, schemaVersion:"dcmknife/v1",
     commands:[{name, description, subcommands:[…], options:[{names, description, required, arity, defaultValue}], positionals:[…], formats:["text","json","jsonl"?]}],
     errorCodes:[{code, exitCode, message, hint}],
     warningCodes:[…],
     exitCodes:{"0":"成功","1":"DICOM 层失败","2":"参数或环境错误","3":"需要确认但未提供"}}
    ```

    这些内容全部从 picocli 的模型和枚举中自动生成，不手写。
  - `schema <command> [--events]`：
    - 读取 classpath 中的 `schemas/<command>.result.schema.json` 或 `schemas/<command>.events.schema.json`，原样放进 `result.schema` 字段；
    - `schema --list` 列出所有可用的 schema。
  - `warningCodes` 从 Task 1 建立的 `WarningCodes` 枚举生成，不手写。

- [x] **Step 1: 编写失败的测试**

```java
@Test void listsEveryCommandAndErrorCode() { var j = h.run("capabilities","--format","json").stdoutJson();
  assertThat(names(j.at("/result/commands"))).contains("version","node","dump","charset","edit","anon","echo","find","store","move","get","scp","capabilities","schema");
  assertThat(codes(j.at("/result/errorCodes"))).containsExactlyInAnyOrderElementsOf(Arrays.stream(ErrorCode.values()).map(Enum::name).toList()); }
@Test void everyResultSchemaIsValidJsonSchemaAndListed() { … SchemaCommand --list 列出的每个 schema 都能被 JsonSchemaFactory 加载 }
// AllCommandsContractTest：对每个命令至少各跑一次成功和失败的调用，覆盖 json 模式（长任务另加 jsonl 模式）
@ParameterizedTest @MethodSource("invocations") void outputMatchesSchemaAndStdoutIsPureJson(Invocation inv) {
  var r = h.run(inv.args());
  ContractAssertions.assertValid(inv.command(), inv.jsonl() ? r.lastJsonLine() : r.stdoutJson());
  if (inv.jsonl()) r.stdoutJsonLines().forEach(l -> ContractAssertions.assertEventValid(inv.command(), l));
  assertThat(r.exitCode()).isEqualTo(inv.expectedExit());
}
```

- [x] **Step 2: 运行测试，确认失败**

  运行：`mvn -q -pl knife-cli -am verify -Dtest='CapabilitiesCommandTest,AllCommandsContractTest'`
  预期：FAIL。

  原始 Task 14 工作树记录显示，新增命令实现前，契约测试因 CLI 不识别 `capabilities` 和 `schema` 而失败。

- [x] **Step 3: 实现两个命令，补齐缺失或不一致的 schema**

  两个命令及结果 schema 已整合。`schema charset fix --events` 返回批处理事件定义，`schema --list` 列出随包提供的定义及对应命令。

- [x] **Step 4: 运行全部测试，确认通过**

  运行：`mvn -q verify`
  预期：BUILD SUCCESS。

  整合后执行 `mvn -B -ntp verify`，369 项测试全部通过，包括 187 项 core 单元测试、47 项 core 集成测试及 135 项 CLI 单元测试。其中新增命令和全量输出契约测试共 57 项。

- [x] **Step 5: 提交**

```bash
git cherry-pick -x 903b4b8 a47bd7e
```

  整合到 `feat/phase1-query-retrieve` 的提交为 `9ad242a` 和 `3ac2ea0`。

  综合评审发现，对端接受存储表示上下文但拒绝 Study Root C-GET 时，CLI 将协商失败误报为内部错误。`b567b15` 增加了回归测试，并改为返回 `NO_ACCEPTED_PRESENTATION_CONTEXT` 和退出码 1，保留表示上下文诊断。

---

### Task 15: 打包分发（win-x64、linux-x64）

**Files:**
- Create: `knife-dist/pom.xml`（并在根 pom 中加入该模块）
- Create: `knife-dist/src/assembly/{win-x64,linux-x64}.xml`
- Create: `knife-dist/launcher/dcmknife.cmd`, `knife-dist/launcher/dcmknife`
- Create: `knife-dist/docs/现场使用说明.md`, `knife-dist/docs/THIRD-PARTY-NOTICES.md`
- Create: `knife-dist/scripts/{fetch-jdks.sh,smoke.sh,smoke.cmd}`
- Create: `knife-cli/src/test/java/io/dcmknife/cli/DcmtkInteropIT.java`（`@Tag("interop")`，只在设置了 `DCMTK_BIN` 时运行）

**Interfaces:**
- Consumes：knife-cli 的 jar 及其全部运行期依赖；`schemas/` 目录。
- Produces：
  - 安装包：`knife-dist/target/dcmknife-<version>-win-x64.zip` 和 `dcmknife-<version>-linux-x64.zip`，每个都附带一个 `.sha256` 校验文件。
  - zip 内的目录结构：

    ```
    dcmknife-<ver>-<platform>/
      dcmknife(.cmd)
      runtime/
      lib/*.jar
      schemas/
      config/
      data/
      logs/
      现场使用说明.md
      THIRD-PARTY-NOTICES.md
    ```

    其中 `config/`、`data/`、`logs/` 是空目录，各放一个 `.keep` 文件，保证 zip 里保留这些目录。

- [x] **Step 1: 编写启动脚本**

  `dcmknife.cmd`：

  ```bat
  @echo off
  setlocal
  set "DK_HOME=%~dp0"
  set "DK_HOME=%DK_HOME:~0,-1%"
  "%DK_HOME%\runtime\bin\java.exe" -Ddcmknife.home="%DK_HOME%" -Xss1m -cp "%DK_HOME%\lib\*" io.dcmknife.cli.Main %*
  exit /b %ERRORLEVEL%
  ```

  `dcmknife`（权限设为 0755）：

  ```sh
  #!/bin/sh
  DK_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
  exec "$DK_HOME/runtime/bin/java" -Ddcmknife.home="$DK_HOME" -cp "$DK_HOME/lib/*" io.dcmknife.cli.Main "$@"
  ```

  **启动脚本不要设置 `stdout.encoding`**。text 模式要沿用控制台自己的编码，否则中文 Windows 上会乱码；json 模式的 UTF-8 输出已经在 OutputWriter 中处理（Task 1）。

- [x] **Step 2: 确定 jlink 需要的模块列表**

  运行：`jdeps --multi-release 21 --ignore-missing-deps --print-module-deps --class-path "knife-cli/target/lib/*" knife-cli/target/knife-cli-*.jar`
  预期：输出一行逗号分隔的模块列表。把它固定写进 `knife-dist/pom.xml` 的 `jlink.modules` 属性，并额外加上 `jdk.crypto.ec` 和 `jdk.charsets`。**jdk.charsets 必不可少**：GB18030 和 GBK 编码都在这个模块里。

- [x] **Step 3: 配置 jlink 和打包流程**
  - **准备目标平台 JDK**：
    - `fetch-jdks.sh` 从 Adoptium 下载 Temurin 21 的 windows-x64 和 linux-x64 压缩包，解压到 `knife-dist/jdks/<platform>/`。这个目录已加入 .gitignore。
    - 下载地址放在脚本顶部的变量里，方便以后改。
  - **jlink**：
    - knife-dist 用 `exec-maven-plugin` 为每个平台分别调用一次 `${java.home}/bin/jlink`；
    - 模块路径用 `--module-path knife-dist/jdks/<platform>/jmods`；
    - 参数：`--add-modules ${jlink.modules} --strip-debug --no-header-files --no-man-pages --compress zip-6 --output target/runtime-<platform>`。
  - **组装 zip**：`maven-assembly-plugin` 根据两个 assembly 描述文件生成 zip，Linux 包中启动脚本的权限设为 0755。
  - **校验文件**：用 antrun 的 `<checksum algorithm="SHA-256">` 生成 `.sha256`。
  - **Maven profile**：整个打包流程放在 `dist` profile 下，默认构建不执行，避免日常开发也要下载 JDK。

- [x] **Step 4: 编写现场使用说明和第三方许可声明**

  `现场使用说明.md` 用中文编写，包括以下几部分：
  - 解压即用的方法；
  - 常用命令示例：echo、store、find MWL、`scp store`、`scp mwl --init-sample`、dump --charset-check、anon；
  - 生产节点的保护机制；
  - 防火墙放行的方法，以及改用远程模式的建议；
  - Agent 调用的入口：`dcmknife capabilities --format json`；
  - 退出码说明。

  `THIRD-PARTY-NOTICES.md` 列出 dcm4che（以 MPL 1.1 授权使用）、picocli、Jackson、logback、slf4j，以及 Temurin 运行时（GPLv2 with Classpath Exception）。

- [x] **Step 5: 构建，然后在 Windows 上跑冒烟测试**

  先构建：

  运行：`sh knife-dist/scripts/fetch-jdks.sh && mvn -q -Pdist -DskipTests package`
  预期：两个 zip 和对应的 `.sha256` 都已生成；每个 zip 不超过 80 MB。

  再跑冒烟测试：

  运行：`knife-dist\scripts\smoke.cmd knife-dist\target\dcmknife-<ver>-win-x64.zip`
  预期：脚本输出 `SMOKE OK`。

  smoke 脚本依次执行以下步骤：
  1. 把 zip 解压到一个路径含中文和空格的临时目录；
  2. 运行 `dcmknife version --format json`，要求退出码为 0；
  3. 启动 `dcmknife scp store --port 0 --duration 20 --format jsonl`，在后台运行；
  4. 从 `scp_started` 事件中读出端口，然后运行 `dcmknife echo DCMKNIFE@127.0.0.1:<端口> --format json`，要求退出码为 0。

- [x] **Step 6: 在 Linux 上跑冒烟测试**

  可以用 Docker：`docker run --rm -v <target>:/w:ro -v <scripts>:/s:ro eclipse-temurin:21-jre sh /s/smoke.sh /w/dcmknife-<ver>-linux-x64.zip`。用 `knife-dist/target` 和 `knife-dist/scripts` 的绝对路径分别替换 `<target>` 和 `<scripts>`。测试时使用 ZIP 自带的 Java 运行时。

  2026-12-11 在 Docker Desktop 的 Linux x86-64 容器中使用实际 Linux 便携包验证，中文含空格目录下的版本查询、本地 SCP 和 C-ECHO 均通过，输出 `SMOKE OK`，退出码 0。

- [x] **Step 7: DCMTK 互通测试（可选，手动执行）**

  `DcmtkInteropIT` 覆盖以下 5 个场景：
  1. DCMTK 的 `echoscu` 连接我们的 `scp store`；
  2. DCMTK 的 `storescu` 向我们的 `scp store` 发送一个 CT 文件；
  3. 我们的 `store` 向 DCMTK 的 `storescp` 发送；
  4. DCMTK 的 `findscu -W` 查询我们的 `scp mwl`，并且能看到中文姓名；
  5. 我们的 `find --level MWL` 查询 DCMTK 的 `wlmscpfs`。如果没有现成的 worklist 文件，这一项可以跳过。

  设置 `DCMTK_BIN` 指向 DCMTK 的 `bin` 目录。第五个场景需将 `DCMTK_WLM_DIR` 指向工作列表根目录，其 `DCMKNIFE/` 子目录包含 `.wl` 和 `lockfile`。可用 DCMTK 自带示例及 `dump2dcm` 生成 `.wl`。运行 `mvn -B -ntp -pl knife-cli -am verify -Pinterop -Dit.test=DcmtkInteropIT`。

  2026-12-11 使用 OFFIS DCMTK 3.6.9 Windows x64 和随包的工作列表示例执行 `mvn -B -ntp verify -Pinterop`。5 个互操作场景全部通过，未跳过。全量构建通过 375 项测试，包括 187 项 core 单元测试、47 项 core 集成测试、136 项 CLI 单元测试和 5 项互操作测试。

- [x] **Step 8: 提交**

```bash
git add -A && git commit -m "build: jlink-based portable zips for win-x64 and linux-x64 with launchers and field guide"
```

---

## 与设计文档的对照（自检结果）

| 设计文档条目 | 对应任务 |
|---|---|
| §2 目标 1：看文件 | Task 3、4 |
| §2 目标 2：改文件（edit、anon；`gen` 在第三步） | Task 5、6 |
| §2 目标 3：SCU | Task 8、10、12、13 |
| §2 目标 4：SCP（store、mwl；qr 在第三步） | Task 9、11 |
| §2 目标 5、§5.4：协商诊断 | Task 7、8，以及各网络任务中的 diagnosis 字段 |
| §2 目标 7：win-x64 和 linux-x64 安装包 | Task 15 |
| §2 目标 8、§5.12：Agent 调用约定 | Task 1、14，以及每个命令的 schema 和契约测试 |
| §2 反目标：生产节点保护、不覆盖原文件、防火墙 | Task 2、10、13；Task 5；Task 9 |
| §5.5 字符集 | Task 4 |
| §5.6 脱敏 | Task 6 |
| §5.7 Storage 和 MWL 模拟服务端 | Task 9、11 |
| §5.9 便携目录 | Task 2、15 |
| §5.11 规模（store 批量发送、断点续传、并发、流式处理） | Task 3、5、6、10（含 StoreScaleIT） |
| §5.13 测试：单元测试、集成测试、互通测试、冒烟测试、规模测试、契约测试 | 各任务；Task 15 Step 5–7；Task 10；Task 14 |

**不在第一步范围内**（按设计文档的分阶段安排）：
- 第二步：`ui` 界面。
- 第三步：QR SCP 和 SQLite 索引、`gen` 测试文件生成、缩略图、mac 和 linux-aarch64 平台。

**本计划自行做的决定**（设计文档中没有明确规定）：
1. dcm4che 用 5.36.0，而不是设计文档写的 5.34.x。
2. 新增 `charset check|fix` 子命令。
3. 外层 JSON 新增 `warnings` 字段。
4. json 模式下文件数超过 1000 时，提示改用 jsonl。
5. 脱敏输出按 UID 命名，避免文件名中带出患者信息。
6. 映射表默认写到 `data/anon/`，不放在输出目录里。
7. 防火墙检查改为读注册表，不用 netsh，因为注册表的输出不随系统语言变化。
8. Storage SCP 默认严格校验被叫 AE，以便复现真实 PACS 的行为。
9. MWL 查询支持 SPS 键自动归位。
