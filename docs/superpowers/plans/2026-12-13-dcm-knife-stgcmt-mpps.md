# Storage Commitment 与 MPPS 模拟端 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让 `scp store` 能模拟 PACS 回复存储承诺，让 `scp mwl` 能模拟 RIS 接收 MPPS，命令行、Web 界面、MCP 都可用。

**Architecture:** 在 knife-core 的 `StorageScp` 上注册 Storage Commitment Push Model 的 N-ACTION 服务，在 `MwlScp` 上注册 MPPS 的 N-CREATE/N-SET 服务。判定、故障策略、MPPS 存储与检查写成不依赖网络的纯类，先做单元测试，再接到服务上。knife-cli 只加参数、事件 schema 和文本输出；knife-server 和 knife-ui 透传选项、展示记录；MCP 工具参数自动生成。

**Tech Stack:** Java 21、dcm4che 5.36.0、picocli、Javalin、Vue 3、JUnit 5 + AssertJ。

**Spec:** `docs/superpowers/specs/2026-12-13-stgcmt-mpps-design.md`

## Global Constraints

- Java 21，dcm4che 5.36.0，不加新依赖；Maven 离线可构建（`-o`）。
- 文件 UTF-8、LF、两空格缩进；代码注释和用户可见文字用中文。
- CLI 退出码不变；JSON schema 只做新增，已有字段不改；结构化输出只走 stdout，诊断走 stderr。
- 一次承诺请求按最多 100,000 个实例设计，逐个查找不能全表扫描。
- 新增数据只写便携目录 `data/` 下（MPPS 默认 `data/mpps/`）。
- 承诺成功只给收图目录（`--dir`）里确实有、文件仍在、SOP 类一致的实例；不区分来源。
- 失败、回报失败、MPPS 问题都要有中文原因和建议。
- SOP Class UID：Storage Commitment Push Model `1.2.840.10008.1.20.1`，MPPS `1.2.840.10008.3.1.2.3.3`；承诺实例 UID 固定为 `1.2.840.10008.1.20.1.1`。
- 失败原因码：`0x0112` 找不到实例或文件已不在，`0x0119` SOP 类不一致，故障模拟默认 `0x0110`。
- 单模块测试一律加 `-am`（否则会用到 .m2 里过期的 knife-core）。

## Review Focus

- 设备在收到 N-ACTION-RSP 后立刻断开（很多设备如此），`auto` 必须改用新关联回报，而不是报错。→ Task 3 `autoFallsBackToNewAssociationWhenRequesterClosed`。
- 一次承诺请求带 100,000 个实例：查找要走索引，事件里的失败列表封顶 1000 条。→ Task 1 `failuresAreCappedAt1000`、Task 8 scale 用例。
- 回报还在 `--commit-delay` 等待中时服务被停止（`--max-files`、Ctrl+C、MCP stop）：在限时内发完或记为失败，进程不能卡住。→ Task 3 `stopWaitsForPendingReportThenRecordsFailure`。
- MPPS 的 SOP Instance UID 来自对方，用作文件名时不能穿越目录。→ Task 4 `unsafeUidIsStoredUnderSafeFileName`。
- N-SET 只带部分属性、序列整体替换、字符集与 N-CREATE 不同：合并结果要符合标准（N-SET 中出现的属性整体替换原值）。→ Task 4 `setReplacesWholeSequenceAndKeepsOthers`。

---

### Task 1: 承诺判定与故障策略（纯逻辑）

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/stgcmt/CommitLookup.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/stgcmt/CommitFaults.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/stgcmt/CommitEvaluator.java`
- Modify: `knife-core/src/main/java/io/dcmknife/core/qr/QrIndex.java`（新增按 SOP Instance UID 查找）
- Test: `knife-core/src/test/java/io/dcmknife/core/stgcmt/CommitEvaluatorTest.java`

**Interfaces:**
- Produces:
  - `interface CommitLookup { Optional<Found> find(String sopInstanceUid); record Found(String sopClassUid, Path path) {} }`
  - `static CommitLookup CommitLookup.index(QrIndex index, Path receiveDir)`：只认 `receiveDir` 下的记录。
  - `final class CommitLookup.Memory implements CommitLookup`：`void add(String iuid, String cuid, Path path)`，线程安全。
  - `QrIndex.findBySopInstanceUid(Path root, String sopIuid) -> List<CommitLookup.Found>`（走 `instance_sop` 索引）。
  - `record CommitFaults(Set<String> failUids, Integer failEvery, int failReason)`，`static CommitFaults NONE`。
  - `record CommitItem(String sopClassUid, String sopInstanceUid)`。
  - `record CommitFailure(String sopInstanceUid, String sopClassUid, int reason, String reasonText)`。
  - `record CommitOutcome(List<CommitItem> succeeded, List<CommitFailure> failed)`。
  - `CommitEvaluator.evaluate(List<CommitItem> items, CommitLookup lookup, CommitFaults faults) -> CommitOutcome`。
  - `CommitEvaluator.cappedFailures(List<CommitFailure>) -> List<CommitFailure>`（最多 1000）。

- [ ] **Step 1: 写失败的测试 `CommitEvaluatorTest`**
  - `presentFileWithSameClassSucceeds`：Memory 中有该实例、文件存在、类一致 → succeeded 含它。
  - `missingInstanceFailsWith0x0112`；`deletedFileFailsWith0x0112`（Memory 有记录但文件已删）。
  - `classMismatchFailsWith0x0119`。
  - `failUidFailsWithConfiguredReason`（reason 0x0110，且覆盖本来能成功的实例）。
  - `failEveryFailsEveryNth`：10 个都存在、every=3 → 第 3、6、9 个失败。
  - `missingAndFaultPrefersRealReason`：找不到的实例即便也命中故障，原因仍是 0x0112。
  - `failuresAreCappedAt1000`：1500 个失败 → `cappedFailures` 长 1000。
  - `indexLookupOnlyMatchesReceiveDir`：用 `QrIndex` 在两个根下各放一个同 UID 文件，`CommitLookup.index(idx, dirA)` 只返回 dirA 的。
  - 每条失败的 `reasonText` 为中文、非空。

- [ ] **Step 2: 运行，确认失败**
  Run: `mvn -B -ntp -o -pl knife-core -am test -Dtest=CommitEvaluatorTest -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: 编译失败（类不存在）。

- [ ] **Step 3: 实现上述类与 `QrIndex.findBySopInstanceUid`**
  查找用 `instance_sop` 索引按 UID 取行，再在 Java 中按路径是否在 root 下过滤；文件存在性用 `Files.isRegularFile`。

- [ ] **Step 4: 运行，确认通过**（同 Step 2 命令，Expected: PASS）

- [ ] **Step 5: Commit** `feat: evaluate storage commitment requests against received files`

### Task 2: N-ACTION 处理与原关联回报

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/stgcmt/CommitOptions.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/stgcmt/CommitService.java`
- Modify: `knife-core/src/main/java/io/dcmknife/core/scp/StorageScpOptions.java`、`StorageScp.java`、`ScpSummary.java`、`ScpBase.java`
- Test: `knife-core/src/test/java/io/dcmknife/core/stgcmt/CommitScpIT.java`、`knife-core/src/test/java/io/dcmknife/core/stgcmt/TestCommitScu.java`（test 目录下的测试用 SCU）

**Interfaces:**
- Consumes: Task 1 全部。
- Produces:
  - `record CommitOptions(boolean enabled, ReplyMode reply, String replyTo, Integer replyPort, CommitFaults faults, Duration delay)`，`enum ReplyMode { AUTO, SAME, NEW }`，`static CommitOptions DEFAULT`（启用、AUTO、无故障、0 延迟）。
  - `StorageScpOptions` 末尾新增参数 `CommitOptions commit`（null 视为 DEFAULT）；保留旧的 8 参数构造器以免改动现有调用处。
  - `ScpSummary` 新增可空字段 `Integer commitRequests, Integer commitReportsFailed, Integer mppsCreated, Integer mppsSet, Integer mppsRejected`，JSON 中为 null 时不输出；旧构造器保留。
  - 事件 `commit_request {callingAet, transactionUid, count}`、`commit_report {transactionUid, succeeded, failed, failures[], failuresTruncated, mode, destination, ok, diagnosis?}`。
  - `scp_started` 数据在启用时加 `commit: true`。
  - `TestCommitScu`：`static Result request(int port, String calledAet, List<CommitItem> items, boolean keepOpenMs...)`，可在原关联上等 N-EVENT-REPORT，也可同时监听一个端口收新关联的回报。

- [ ] **Step 1: 写失败的测试 `CommitScpIT`**（loopback，store 用现有测试发送工具先发图）
  - `sameAssociationReportsSuccess`：发 3 张图后请求承诺，原关联上收到 Event Type 1，3 个成功；事件有 `commit_request` 和 `commit_report{mode:"same", ok:true}`。
  - `partialFailureUsesEventType2`：请求含 1 个未发送的 UID → Event Type 2，Failed SOP Sequence 中原因 0x0112。
  - `noCommitRejectsPresentationContext`：`enabled=false` 时承诺类的表示上下文被拒，N-ACTION 发不出去。
  - `summaryCountsCommitRequests`：summary 的 `commitRequests` 为 1。

- [ ] **Step 2: 运行确认失败**
  Run: `mvn -B -ntp -o -pl knife-core -am verify -Dit.test=CommitScpIT -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: 编译失败或用例失败。

- [ ] **Step 3: 实现**
  `CommitService` 继承 dcm4che `AbstractDicomService`（服务类 `1.2.840.10008.1.20.1`），处理 `N_ACTION_RQ`：校验 Action Type ID 为 1、实例 UID 为 `1.2.840.10008.1.20.1.1`（否则回 `0x0123`/`0x0117` 并给诊断），立即回成功响应；在 ScpBase 的线程池中计算结果并在原关联上 `as.neventReport(...)`。`StorageScp` 在启用时加 SCP 角色的传输能力并注册服务；收图成功后把实例加入 `CommitLookup.Memory`（`--no-index` 时用它，有索引时用 `CommitLookup.index`）。

- [ ] **Step 4: 运行确认通过**（Expected: PASS）

- [ ] **Step 5: Commit** `feat: answer storage commitment requests from the Storage SCP`

### Task 3: 新关联回报、auto、延迟、停止与退出条件

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/stgcmt/ReportSender.java`
- Modify: `CommitService.java`、`ScpBase.java`、`ScpRunner.java`、`ScpExitCondition.java`
- Modify: `knife-cli/src/main/java/io/dcmknife/cli/commands/ScpCommand.java`（关机钩子等待时长）、`knife-cli/src/main/java/io/dcmknife/cli/mcp/BackgroundServices.java`（stop 等待时长）
- Test: `CommitScpIT.java`（新增用例）、`knife-core/src/test/java/io/dcmknife/core/scp/ScpExitConditionTest.java`

**Interfaces:**
- Consumes: Task 2 的 `CommitOptions`、`CommitService`。
- Produces:
  - `ReportSender.send(Node target, String transactionUid, CommitOutcome outcome) -> SendResult`：用 `ScuConnector` 建立关联，请求承诺类的表示上下文并带 Role Selection（SCU=false、SCP=true），发 N-EVENT-REPORT。
  - 目标解析：`replyTo`（节点名或 `AE@主机:端口`，用现有 `NodeRef`/`NodeResolver`）→ 节点表中 AE 等于请求方 Calling AE 的节点 → 请求方 IP + `replyPort` → 都没有则 `commit_report{ok:false}`，诊断提示配置其一。
  - 出站关联的 `association` 事件带 `outbound: true`；`ScpRunner.counting` 不把它计入关联数和空闲计时。
  - `ScpExitCondition.onActivity()`：`commit_request`、`commit_report`、`mpps_received` 事件调用它，只刷新空闲计时。
  - `ScpBase.stop()`：先停止监听，再等待未完成的回报，最长 `delay + 15s`；超时的记 `commit_report{ok:false, diagnosis:"服务停止前未能发出回报"}`。子类通过 `protected Duration pendingWorkGrace()` 提供等待上限（默认 3 秒，即现有 `STOP_GRACE_MS`）。
  - CLI 关机钩子等待时长、MCP `scp_*_stop` 等待时长在 `--commit-delay` 生效时各加上 delay。

- [ ] **Step 1: 写失败的测试**
  - `newModeReportsOnSeparateAssociation`：`TestCommitScu` 监听端口，`replyTo=AE@127.0.0.1:<端口>` → 在新关联上收到报告；`commit_report.mode == "new"`。
  - `autoFallsBackToNewAssociationWhenRequesterClosed`：设备收到 N-ACTION-RSP 后立刻释放关联，`delay=1s` → 新关联收到报告。
  - `replyTargetFromNodesByCallingAet`：节点表中有 AE 相同的节点 → 发往该节点。
  - `noReplyTargetGivesChineseDiagnosis`：`new` 模式、无目标 → `ok:false`，`diagnosis` 含"--commit-reply-to"。
  - `outboundAssociationNotCounted`：`--max-associations 1` 等价条件下，回报关联不导致提前退出，最终 summary 的 `associations` 只含入站。
  - `stopWaitsForPendingReportThenRecordsFailure`：`delay=2s` 时立即 stop → 报告仍发出；目标不可达且 delay 大时，stop 在 `delay+15s` 内返回并有 `ok:false` 事件。
  - `ScpExitConditionTest.activityRefreshesIdleOnly`。

- [ ] **Step 2: 运行确认失败**（命令同 Task 2，`-Dit.test=CommitScpIT` 加 `-Dtest=ScpExitConditionTest`）

- [ ] **Step 3: 实现**（按 Interfaces）

- [ ] **Step 4: 运行确认通过**

- [ ] **Step 5: Commit** `feat: send commitment reports on a new association and drain them on stop`

### Task 4: MPPS 存储、状态机、内容检查与 Worklist 对照（纯逻辑）

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/mpps/MppsStore.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/mpps/MppsChecker.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/mpps/WorklistLink.java`
- Create: `knife-core/src/main/java/io/dcmknife/core/mpps/MppsFinding.java`
- Test: `knife-core/src/test/java/io/dcmknife/core/mpps/MppsStoreTest.java`、`MppsCheckerTest.java`、`WorklistLinkTest.java`

**Interfaces:**
- Produces:
  - `record MppsFinding(String level /* error|warn */, String code, String messageZh)`。
  - `MppsStore(Path dir)`：启动时读入目录下已有 `.dcm`；`Result create(String iuid, Attributes attrs)`、`Result set(String iuid, Attributes mods)`；`record Result(int status, Integer errorId, String messageZh, Attributes merged)`。按设计 §5.2 的表返回 `0x0111`、`0x0106`、`0x0112`、`0x0110`+`0xA310`；成功后写 `<dir>/<安全文件名>.dcm`。
  - `MppsChecker.check(String op, Attributes merged) -> List<MppsFinding>`：设计 §5.2 内容检查各项，代码如 `MISSING_PPS_ID`、`MISSING_END_DATETIME`、`EMPTY_PERFORMED_SERIES`。
  - `WorklistLink.match(Attributes merged, List<Attributes> worklist) -> Match`；`record Match(boolean matched, String by, String accessionNumber, String patientId, String patientName, List<MppsFinding> findings)`，按 Accession Number → Scheduled Procedure Step ID → Study Instance UID 的顺序，多条命中取第一条并加 warn。

- [ ] **Step 1: 写失败的测试**
  - `MppsStoreTest`：`createThenSetCompleted`、`duplicateCreateIs0x0111`、`createNotInProgressIs0x0106`、`setUnknownIs0x0112`、`setAfterCompletedIs0x0110WithA310`、`setReplacesWholeSequenceAndKeepsOthers`、`reloadsFromDirAfterRestart`、`unsafeUidIsStoredUnderSafeFileName`（UID 含 `../`）。
  - `MppsCheckerTest`：每个 1 类属性缺失各报一条 error；完成时缺结束时间报 error；COMPLETED 无序列报 warn；完整的 MPPS 无 findings。
  - `WorklistLinkTest`：按 Accession 命中；患者 ID 不一致报 error；无命中报 warn `UNSCHEDULED`；Accession 命中两条报 warn。

- [ ] **Step 2: 运行确认失败**
  Run: `mvn -B -ntp -o -pl knife-core -am test -Dtest='Mpps*Test,WorklistLinkTest' -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: 编译失败。

- [ ] **Step 3: 实现**

- [ ] **Step 4: 运行确认通过**

- [ ] **Step 5: Commit** `feat: store and check MPPS instances against the worklist`

### Task 5: MWL SCP 接收 MPPS

**Files:**
- Modify: `knife-core/src/main/java/io/dcmknife/core/mwl/MwlScp.java`、`MwlScpOptions.java`
- Test: `knife-core/src/test/java/io/dcmknife/core/mwl/MppsScpIT.java`

**Interfaces:**
- Consumes: Task 4。
- Produces:
  - `MwlScpOptions` 新增 `boolean mppsEnabled, Path mppsDir`（保留旧构造器：默认启用，目录由调用方给出；为 null 时不启用 MPPS）。
  - 事件 `mpps_received {op, sopInstanceUid, status, callingAet, responseStatus, worklistMatch, findings}`；summary 的 `mppsCreated`、`mppsSet`、`mppsRejected`。
  - `scp_started` 数据在启用时加 `mpps: true`、`mppsDir`。

- [ ] **Step 1: 写失败的测试 `MppsScpIT`**（loopback，用 dcm4che `Association.ncreate/nset` 写测试 SCU）
  - `createThenCompleteIsRecordedAndMatched`：Worklist 用 `--init-sample` 的示例数据，N-CREATE 带示例的 Accession → `mpps_received{op:"create", worklistMatch.matched:true}`；N-SET COMPLETED → `status:"COMPLETED"`，文件已写入 mppsDir。
  - `setAfterCompletedIsRefused`：响应状态 0x0110。
  - `findingsAreReportedButCreateAccepted`：缺 Modality → 响应成功，findings 含 error。
  - `noMppsRejectsPresentationContext`。

- [ ] **Step 2: 运行确认失败**（`-Dit.test=MppsScpIT`）

- [ ] **Step 3: 实现**：用 dcm4che 的 `BasicMPPSSCP`（覆盖 create/set）或 `AbstractDicomService`，由实现者按 API 选择；每次收到后重新读取当前 Worklist 做对照。

- [ ] **Step 4: 运行确认通过**

- [ ] **Step 5: Commit** `feat: receive MPPS in the MWL SCP`

### Task 6: 命令行参数、schema 与 MCP

**Files:**
- Modify: `knife-cli/src/main/java/io/dcmknife/cli/commands/ScpCommand.java`、`ScpTextView`（所在文件按现有结构）
- Modify: `knife-cli/src/main/resources/schemas/scp.events.schema.json`、`scp.result.schema.json`
- Test: `knife-cli` 中现有的 scp 命令测试与契约测试（`OutputContractTest`、`AllCommandsContractTest`），新增 `knife-cli/src/test/java/io/dcmknife/cli/commands/ScpCommitMppsCommandTest.java`；`knife-cli/src/test/java/io/dcmknife/cli/mcp/PhiMaskerTest.java`

**Interfaces:**
- Consumes: Task 2、3、5。
- Produces（参数名即契约）：
  - `scp store`：`--no-commit`、`--commit-reply auto|same|new`、`--commit-reply-to <节点名|AE@主机:端口>`、`--commit-reply-port <端口>`、`--commit-fail-uid <UID>`（可重复）、`--commit-fail-every <N>`、`--commit-fail-reason <状态码>`、`--commit-delay <秒>`。
  - `scp mwl`：`--no-mpps`、`--mpps-dir <目录>`（默认 `便携目录/data/mpps`）。
  - 启用承诺时 stderr 输出中文提示："设备收到成功的存储承诺后可能删除本地影像，测试时请确认设备的自动删除设置。"
  - MCP：`--mpps-dir` 加入路径参数检查清单（须在允许的根内）；`--commit-reply-to` 不需要生产确认。

- [ ] **Step 1: 写失败的测试**
  - 命令测试：`commitOptionsReachTheScp`（JSON 输出的 `scp_started.commit == true`）、`noCommitOmitsCommitFlag`、`commitWarningGoesToStderrNotStdout`、`invalidCommitReplyIsInvalidArgument`（退出码 2）、`mppsDirDefaultsUnderData`。
  - 契约测试：新事件、新汇总字段按 schema 校验通过；schema 断言更新。
  - `PhiMaskerTest.mppsAndCommitEventsAreMasked`：`mpps_received.worklistMatch.patientId/patientName` 为 `***`。
  - MCP：`GuardsTest` 或 `CommandToolsTest` 中 `mppsDirOutsideRootIsRejected`。

- [ ] **Step 2: 运行确认失败**
  Run: `mvn -B -ntp -o -pl knife-cli -am test -Dtest='ScpCommitMppsCommandTest,OutputContractTest,AllCommandsContractTest,PhiMaskerTest,GuardsTest' -Dsurefire.failIfNoSpecifiedTests=false`

- [ ] **Step 3: 实现**

- [ ] **Step 4: 运行确认通过**

- [ ] **Step 5: Commit** `feat: expose storage commitment and MPPS options on scp store and scp mwl`

### Task 7: Web 界面

**Files:**
- Modify: `knife-server/src/main/java/io/dcmknife/server/ScpApi.java`
- Modify: `knife-ui/src/ScpPage.vue`、`knife-ui/src/ScpPanel.vue`（及 `api.js` 如需要）
- Test: `knife-server` 中 ScpApi 的现有测试文件（新增用例）

**Interfaces:**
- Consumes: Task 2、3、5 的选项与事件。
- Produces：ScpApi 的启动请求接受 store 的承诺选项（reply、replyTo、replyPort、failUids、failEvery、failReason、delaySeconds、enabled）和 mwl 的 `mpps` 开关；快照中的事件原样带出 `commit_request`、`commit_report`、`mpps_received`。

- [ ] **Step 1: 写失败的 ScpApi 测试**：`storeStartWithCommitOptions`（快照中 `scp_started.commit` 为 true）、`mwlSnapshotCarriesMppsEvents`。
- [ ] **Step 2: 运行确认失败**：`mvn -B -ntp -o -pl knife-server -am test -Dtest=ScpApi* -Dsurefire.failIfNoSpecifiedTests=false`
- [ ] **Step 3: 实现 ScpApi 与界面**：Storage SCP 面板加"存储承诺"设置区和"承诺记录"列表（每个请求一行：时间、对方 AE、成功/失败数、回报方式、结果，可展开看失败实例）；MWL 面板加 MPPS 开关和"MPPS 记录"列表（状态、对照结果、问题数，可展开看诊断）。
- [ ] **Step 4: 运行确认通过**，并 `mvn -B -ntp -o -pl knife-server -am package -DskipTests` 确认前端构建通过。
- [ ] **Step 5: Commit** `feat: show storage commitment and MPPS records in the SCP page`

### Task 8: 规模测试、文档与完整验证

**Files:**
- Create: `knife-core/src/test/java/io/dcmknife/core/stgcmt/CommitScaleIT.java`（归入 `-Pscale`，按现有 scale 用例的命名或分组方式）
- Modify: `knife-dist/docs/现场使用说明.md`（新增存储承诺、MPPS 小节，含防丢图提示）、`README.md`（功能列表）、`docs/superpowers/specs/2026-12-11-dcm-knife-design.md`（§2 非目标中注明第二版已做模拟端）

- [ ] **Step 1: 写 `CommitScaleIT`**：索引中放 100,000 条实例记录（直接写索引，不必真发图），一次承诺请求全部查完并回报的时间小于 60 秒，且失败列表封顶 1000。
- [ ] **Step 2: 运行**：`mvn -B -ntp -o -Pscale -pl knife-core -am verify -Dit.test=CommitScaleIT -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false`，Expected: PASS。
- [ ] **Step 3: 更新文档**。
- [ ] **Step 4: 完整验证**：`mvn -B -ntp -o verify` 全部通过；`mvn -B -ntp -o -Pdist -DskipTests package` 后 `python knife-dist/scripts/phase3-smoke.py knife-dist/target/dcmknife-0.1.0-SNAPSHOT-win-x64.zip` 返回 0，`python -B knife-dist/scripts/mcp-trial.py <同一 zip>` 返回 0。
- [ ] **Step 5: Commit** `docs: document the storage commitment and MPPS simulators`
