# dcm-knife 二期第三批：发送与批处理页 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 `dcmknife ui` 中加入“发送”页和“批处理”页：选文件或目录发给节点，实时显示进度和逐文件结果；批量修改 tag、脱敏、字符集修复也在后台任务里运行并显示进度。两类任务都可以停止，停止的发送任务可以继续。

**Architecture:** core 增加协作式停止：发送和批量改写在处理每个文件前检查停止标记，未处理的文件分别记为 `NOT_SENT` 或不处理。server 增加 `TaskRegistry`：任务在后台线程运行，事件折叠成快照（计数、最近结果、失败、关联报告、最终结果），前端每 500 ms 轮询一次快照。`TaskApi` 负责启动和停止发送、批量修改、脱敏、字符集修复四类任务。前端把文件检查页的浏览器抽成可多选的 `FilePicker` 组件，供发送页和批处理页共用。

**Tech Stack:** Java 21、dcm4che 5.36.0、Javalin 7.3.0、Vue 3.5 + Vite 8、JUnit 5 + AssertJ。

**Spec:** `docs/superpowers/specs/2026-12-11-dcm-knife-design.md`（§5.3 第 3、6 项，§5.6 脱敏，§5.11 规模，§2 反目标“误发到生产 PACS”“静默改坏原文件”）。上一批见 `docs/superpowers/plans/2026-12-12-dcm-knife-phase2-files.md`。

## Global Constraints

- 向生产节点执行 C-STORE 前必须二次确认：界面要求输入节点名，后端仍由 `ProductionGuard.check(node, confirmProduction)` 把关，界面不能绕过。
- 所有修改默认写到新目录。原地修改须显式选择，并保留 `.bak`（复用 `BatchRewriter`）。脱敏只能写到输出目录（`AnonOptions` 已强制）。
- 映射表含敏感信息：界面显示映射表路径，并给出“含原始患者信息，请妥善保管”的提示。
- 规模：单次 1,000–100,000 个文件。任务快照的大小与文件数无关：最近结果最多 200 条，失败最多 1,000 条，关联报告最多 50 份。
- 失败一律给出中文原因和下一步建议（`KnifeException` → `{code, message, hint}`）。
- HTTP 只监听 127.0.0.1，现有的 Host/Origin 校验和 `X-Dcmknife-Request` 头校验覆盖新接口。
- 不改变现有 CLI 的参数、退出码和 JSON/JSONL 契约。core 新增的重载保持旧签名不变。
- 代码风格：UTF-8、两空格缩进；DICOM 逻辑在 core，任务调度和 HTTP 映射在 server。

## Review Focus

1. **向生产节点发送**：不带确认、或确认名与节点名不一致时，必须返回 409 且一个文件都不发；带正确的节点名才开始发送。由 `TaskApiTest.productionSendRequiresMatchingConfirmation` 覆盖。
2. **10 万个文件的任务**：轮询快照的大小不能随文件数增长，后端内存也不能保存每个文件的事件。由 `TaskRegistryTest.snapshotIsBoundedForLargeTasks` 覆盖。
3. **发送中途停止**：已发出的文件保持成功，剩下的记为 `NOT_SENT`，任务状态为 `STOPPED`；随后用任务号继续发送，只发剩下的文件。由 `StoreServiceStopIT.stopMarksRemainingNotSentAndResumeSendsTheRest` 覆盖。
4. **同时运行两个任务**：两个任务互不串扰，各自的快照只含自己的结果。由 `TaskRegistryTest.tasksAreIsolated` 覆盖。
5. **启动参数错误**（如节点不存在、输入路径不存在、输出目录在输入目录之内）：同步返回 4xx 和中文原因，不留下“运行中”的僵尸任务。由 `TaskApiTest.invalidStartLeavesNoTask` 覆盖。

---

### Task 1: core 协作式停止

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/event/StopSignal.java`
- Modify: `knife-core/src/main/java/io/dcmknife/core/scu/StoreService.java`
- Modify: `knife-core/src/main/java/io/dcmknife/core/dicom/BatchRewriter.java`
- Modify: `knife-core/src/main/java/io/dcmknife/core/edit/EditService.java`、`knife-core/src/main/java/io/dcmknife/core/anon/AnonService.java`（各加一个带 `StopSignal` 的重载）
- Modify: `knife-core/src/main/java/io/dcmknife/core/result/ErrorCode.java`（在 `TOO_MANY_FILES_FOR_JSON` 前追加 `STOPPED`）
- Test: `knife-core/src/test/java/io/dcmknife/core/scu/StoreServiceStopIT.java`
- Test: `knife-core/src/test/java/io/dcmknife/core/dicom/BatchRewriterTest.java`

**Interfaces:**
- Produces:
  - `public final class StopSignal`：`public static final StopSignal NEVER`，以及 `public void stop()`、`public boolean stopped()`（`volatile` 标记）。
  - `ErrorCode.STOPPED(1, "已按要求停止", "发送任务可用任务号继续；批处理可对未处理的文件重新运行")`
  - `StoreService.run(StoreRequest req, EventSink events, StopSignal stop)`：原来的 `run(req, events)` 委托给它并传入 `StopSignal.NEVER`。发送每个文件前检查标记；停止后，当前批次和其余批次中尚未发送的文件记为 `ItemResult.NOT_SENT`，`code = "STOPPED"`，关联正常释放（release，不 abort）。
  - `BatchRewriter.run(Target, Transform, OutputNamer, EventSink, StopSignal)`：处理每个文件前检查标记，停止后不再处理后续文件，也不为它们记录结果；结束时照常发送最后一次 `progress`。原有的两个重载传入 `NEVER`。
  - `EditService.run(EditRequest, EventSink, StopSignal)`、`AnonService.run(List<Path>, AnonOptions, EventSink, StopSignal)`：旧签名委托给新重载。

- [ ] **Step 1: 写失败测试**
  - `StoreServiceStopIT.stopMarksRemainingNotSentAndResumeSendsTheRest`：用 `TestScp` 收图，写 20 个 CT 文件，`parallel=1`。`EventSink` 在第 5 个 `file_result` 时调用 `stop.stop()`。断言：结果 `succeeded` 在 5–6 之间，`succeeded + notSent == 20`，所有 `NOT_SENT` 项的 `code == "STOPPED"`，SCP 端收到的文件数等于 `succeeded`。再用 `resumeJobId = result.jobId()` 运行一次：`succeeded == 20 - 第一次的 succeeded`，SCP 端累计收到 20 个文件。
  - `BatchRewriterTest.stopSkipsRemainingFiles`：10 个文件；在第 3 个 `file_done` 时停止。断言 `summary.succeeded() == 3`，输出目录中恰好 3 个文件，最后一个事件是 `progress`。

- [ ] **Step 2: 运行确认失败**
  Run: `mvn -B -ntp -pl knife-core verify -Dit.test=StoreServiceStopIT -Dtest=BatchRewriterTest -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: 编译失败（`StopSignal` 不存在）

- [ ] **Step 3: 实现**：按 Interfaces 实现。`StoreService` 的 `worker` 在每个批次开始前也检查标记：已停止时整批记为 `NOT_SENT/STOPPED`，不再建立关联。

- [ ] **Step 4: 运行确认通过**（命令同 Step 2）。Expected：PASS

- [ ] **Step 5: 提交** `git commit -m "feat: let store and batch rewrites stop between files"`

### Task 2: server 任务注册表

**Files:**
- Create: `knife-server/src/main/java/io/dcmknife/server/TaskRegistry.java`
- Create: `knife-server/src/main/java/io/dcmknife/server/TaskSnapshot.java`
- Test: `knife-server/src/test/java/io/dcmknife/server/TaskRegistryTest.java`

**Interfaces:**
- Consumes: Task 1 的 `StopSignal`；`KnifeEvent`、`EventSink`。
- Produces:
  - `public record TaskSnapshot(String id, String kind, String title, String state, Instant startedAt, Instant finishedAt, int done, int total, int failed, List<Map<String, Object>> recent, List<Map<String, Object>> failures, List<Object> associations, Object result, KnifeError error)`
    - `state` 取值：`RUNNING`、`SUCCEEDED`、`FAILED`、`STOPPED`。
    - `recent` 为最近 200 条 `file_result`/`file_done` 事件数据，新的在前。
    - `failures` 为最多 1,000 条 `file_error`/`file_skipped`，以及 `result` 不是 `SUCCESS`/`WARNING` 的 `file_result`。
    - `associations` 为最近 50 条 `association` 事件中的 `report`。
  - `final class TaskRegistry implements AutoCloseable`：
    - `TaskRegistry()`
    - `interface Work { Object run(EventSink events, StopSignal stop); }`
    - `TaskSnapshot start(String kind, String title, Work work)`：在虚拟线程中运行 `work`。
    - `TaskSnapshot get(String id)`：不存在时抛 `KnifeException(TASK_NOT_FOUND)`，在 `ErrorCode` 中追加 `TASK_NOT_FOUND(2, "任务不存在", "任务只保存在本次界面运行期间，请刷新任务列表")`。
    - `List<TaskSnapshot> list()`：新的在前，`recent`、`failures` 和 `associations` 置为空列表。
    - `TaskSnapshot stop(String id)`
    - `void close()`：停止所有任务，最多等待 5 秒。
  - 结束状态的判定：`work` 抛 `KnifeException` 时为 `FAILED`，`error` 取其 `toError()`；其他异常也为 `FAILED`，`error` 为 `INTERNAL_ERROR`；正常返回且 stop 已被调用时为 `STOPPED`；否则为 `SUCCEEDED`。
  - `progress` 事件更新 `done`、`total` 和 `failed`。没有 `progress` 时，`done` 按 `file_result`/`file_done`/`file_error`/`file_skipped` 的条数计数。
  - 只保留最近 50 个已结束的任务。

- [ ] **Step 1: 写失败测试** `TaskRegistryTest`：
  - `runsWorkAndCollectsSnapshot`：work 依次发 3 个 `file_done`、1 个 `file_error`、`progress{done:4,total:4,failed:1}`，返回 `"ok"`。等到不再是 `RUNNING` 后断言：`state == SUCCEEDED`、`done == 4`、`failures.size() == 1`、`result == "ok"`、`recent.get(0)` 是最后一个 `file_done`。
  - `snapshotIsBoundedForLargeTasks`：work 发 100,000 个 `file_done` 和 100,000 个 `file_error`，断言 `recent.size() == 200`、`failures.size() == 1000`、`done == 200000`。
  - `stopSetsStoppedState`：work 循环到 `stop.stopped()` 为真才返回，调用 `stop(id)` 后最终状态为 `STOPPED`。
  - `failureBecomesFailedWithError`：work 抛 `KnifeException(NODE_NOT_FOUND, "x")`，状态为 `FAILED`，`error.code == "NODE_NOT_FOUND"`。
  - `tasksAreIsolated`：同时运行两个任务，各自只看到自己的 `file_done`。
  - `unknownTaskIsNotFound`：`get("nope")` 抛 `TASK_NOT_FOUND`。

- [ ] **Step 2: 运行确认失败**
  Run: `mvn -B -ntp -pl knife-server -am test -Dtest=TaskRegistryTest -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: 编译失败

- [ ] **Step 3: 实现**：每个任务一个 `synchronized` 快照累积器。`get` 返回不可变拷贝。

- [ ] **Step 4: 运行确认通过**（命令同 Step 2）。Expected：6 tests PASS

- [ ] **Step 5: 提交** `git commit -m "feat: run UI tasks in the background with bounded snapshots"`

### Task 3: server 任务接口

**Files:**
- Create: `knife-server/src/main/java/io/dcmknife/server/TaskApi.java`
- Modify: `knife-server/src/main/java/io/dcmknife/server/UiServer.java`（注册 `TaskApi`；`close()` 时关闭 `TaskRegistry`；`statusOf` 增加 `CONFIRMATION_REQUIRED`、`PRODUCTION_CONFIRMATION_MISMATCH -> 409` 和 `TASK_NOT_FOUND -> 404`）
- Modify: `knife-server/src/main/java/io/dcmknife/server/FileApi.java`（把 `absolute(String)` 改为包内可见，供 `TaskApi` 复用）
- Test: `knife-server/src/test/java/io/dcmknife/server/TaskApiTest.java`

**Interfaces:**
- Consumes: Task 1 的各个 `run(..., StopSignal)` 重载，Task 2 的 `TaskRegistry`，以及已有的 `NodeStore.find`、`SettingsStore`、`DiagnosisStore`、`ScuConnector`、`Timeouts.defaults()`。
- Produces（HTTP 契约，Task 4 依赖）：
  - `GET /api/tasks` → `TaskSnapshot[]`（摘要）
  - `GET /api/tasks/{id}` → `TaskSnapshot`
  - `POST /api/tasks/{id}/stop` → `TaskSnapshot`
  - `POST /api/tasks/store`：请求体 `{"node":"<节点名>","inputs":["<绝对路径>"],"parallel":1,"confirmProduction":null,"resumeJobId":null}` → 202 + `TaskSnapshot`（`kind = "store"`）。传 `resumeJobId` 时 `inputs` 可以为空。
  - `POST /api/tasks/edit`：请求体 `{"inputs":[...],"sets":{...},"deletes":[...],"outputDir","inPlace"}` → 202（`kind = "edit"`）
  - `POST /api/tasks/anon`：请求体 `{"inputs":[...],"outputDir","keepUids":false,"patientNamePattern":null,"patientIdPattern":null,"keepPrivate":false}` → 202（`kind = "anon"`）；最终 `result` 为 `AnonResult`
  - `POST /api/tasks/charset-fix`：请求体 `{"inputs":[...],"from","to","outputDir","inPlace"}` → 202（`kind = "charset-fix"`）
  - 校验全部在启动任务前同步完成，失败时直接返回 4xx，不创建任务：节点存在、`ProductionGuard.check`、路径为绝对路径且存在、tag 路径和编码合法、`BatchRewriter.Target` 合法。还要检查输出目录不在输入目录之内：把 `BatchRewriter.checkOutputOutsideInputs` 改为包外可见的 `public static void validate(Target)`，由 `TaskApi` 预先调用。

- [ ] **Step 1: 写失败测试** `TaskApiTest`：用 `UiServer.start(AppPaths.resolve(home, null), 0)` 启动服务，通过 `NodeStore` 保存指向 `TestScp` 的节点。轮询辅助方法每 100 ms 取一次快照，直到状态不是 `RUNNING`，最多等 20 秒。
  - `storeSendsFilesAndReportsResult`：3 个 CT 文件，状态最终为 `SUCCEEDED`，`result.succeeded == 3`，`recent.size() == 3`，`associations.size() >= 1`，SCP 收到 3 个文件。
  - `productionSendRequiresMatchingConfirmation`：节点标记为生产。不带确认时返回 409，`code == "CONFIRMATION_REQUIRED"`；确认名写错时返回 409，`code == "PRODUCTION_CONFIRMATION_MISMATCH"`；以上两种情况 SCP 收到的文件数都为 0，`GET /api/tasks` 为空。带正确确认时返回 202，并最终 `SUCCEEDED`。
  - `invalidStartLeavesNoTask`：节点不存在返回 404，输入不存在返回 404，输出目录在输入目录之内返回 400；之后 `GET /api/tasks` 为空数组。
  - `stopThenResumeStore`：50 个文件，`parallel=1`，启动后立即请求 stop。最终状态为 `STOPPED`，`result.notSent > 0`。再用 `resumeJobId` 启动一次，最终 `SUCCEEDED`，SCP 累计收到 50 个文件。
  - `batchEditWritesOutputs`：目录中 3 个文件，`sets {"(0010,0020):LO":"B1"}`，`outputDir` 指向新目录。最终 `SUCCEEDED`，输出的 3 个文件 PatientID 都为 `B1`。
  - `anonReportsMappingFile`：最终 `result.mappingFile` 指向存在的 CSV，输出文件 PatientName 以 `ANON` 开头。
  - `charsetFixBatch`：GB18030 字节、声明为 ISO_IR 100 的 2 个文件，输出都声明 `ISO_IR 192`。
  - `unknownTaskIs404`：`GET /api/tasks/nope` 返回 404。

- [ ] **Step 2: 运行确认失败**
  Run: `mvn -B -ntp -pl knife-server -am test -Dtest=TaskApiTest -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: FAIL（路由不存在）

- [ ] **Step 3: 实现 `TaskApi`**：构造为 `TaskApi(AppPaths paths, TaskRegistry tasks)`，方法 `void register(JavalinConfig cfg)`。发送任务的 `Work` 内部创建 `ScuConnector`，写法与 `UiServer` 中的 Echo 一致。任务标题，例如“发送 128 个路径 → 质控设备”“脱敏 3 个路径”。

- [ ] **Step 4: 运行确认通过，并回归** `mvn -B -ntp -pl knife-server,knife-cli -am test -Dtest=TaskApiTest,FileApiTest,UiCommandTest -Dsurefire.failIfNoSpecifiedTests=false`。Expected：PASS

- [ ] **Step 5: 提交** `git commit -m "feat: start, poll and stop store and batch tasks over HTTP"`

### Task 4: 发送页、批处理页与文档

**Files:**
- Create: `knife-ui/src/FilePicker.vue`（从 `FilesPage.vue` 中抽出左栏浏览器，新增 `multiple` 模式：每项带复选框，可勾选目录本身，“选中当前目录”按钮；`v-model` 为绝对路径数组）
- Modify: `knife-ui/src/FilesPage.vue`（改用 `FilePicker`，单选模式下行为不变）
- Create: `knife-ui/src/TaskView.vue`（输入 `taskId`，每 500 ms 轮询，结束后停止轮询；显示进度条、计数、停止按钮、最近结果、失败表、关联报告摘要（对端 AE、各 PC 结果和 `explanationZh`）、最终结果；发送任务停止或失败后显示“继续发送”，触发 `resume` 事件）
- Create: `knife-ui/src/SendPage.vue`
- Create: `knife-ui/src/BatchPage.vue`
- Modify: `knife-ui/src/App.vue`（导航增加 `#/send`“发送”和 `#/batch`“批处理”）
- Modify: `knife-ui/src/style.css`
- Modify: `knife-cli/src/test/java/io/dcmknife/cli/UiCommandTest.java`
- Modify: `docs/superpowers/plans/2026-12-11-dcm-knife-phase2-ui.md`、`knife-dist/docs/现场使用说明.md`

**Interfaces:**
- Consumes: Task 3 的全部 HTTP 契约、`/api/nodes`、`/api/files*`。

页面要求：
- **发送页**：左侧用 `FilePicker` 多选；右侧依次是节点下拉框（显示“生产”标记）、并发数（1–8，默认 1）和“开始发送”按钮。目标是生产节点时，先弹出确认面板：“即将向生产节点 X 发送 N 个路径，请输入节点名确认”，输入与节点名一致才能提交。下方是 `TaskView`，以及本次界面运行期间的发送任务列表（来自 `GET /api/tasks`，按 `kind` 过滤），点击可切换查看。
- **批处理页**：页签“批量修改 / 脱敏 / 字符集修复”，输入路径都用 `FilePicker` 多选。
  - 批量修改：tag 路径 + 值的行列表，可增删行，另有删除 tag 的列表。
  - 脱敏：输出目录（必填）、保留 UID、保留私有 tag、姓名规则（默认 `ANON^{n}`）、ID 规则（默认 `ANON{n}`）。完成后显示映射表路径和敏感提示。
  - 字符集修复：源编码、目标编码。
  - 批量修改和字符集修复的输出设置与文件检查页一致：默认写到新目录，勾选后原地修改并保留 `.bak`。
  - 批处理的默认输出目录为“第一个输入路径所在目录/dcmknife-out”。

- [ ] **Step 1: 在 `UiCommandTest` 中补断言**：前端 JS 包含“发送”“批处理”“/api/tasks/store”。运行确认失败：
  Run: `mvn -B -ntp -pl knife-cli -am test -Dtest=UiCommandTest -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: FAIL

- [ ] **Step 2: 按上述要求实现各组件**；节点页和文件检查页的行为保持不变。

- [ ] **Step 3: 运行测试**（命令同 Step 1）。Expected：PASS

- [ ] **Step 4: 手动验证**：启动真实的 `ui` 和 `scp store`，走一遍：选目录发送 → 看进度和逐文件结果 → 中途停止 → 继续发送 → 向生产节点发送时的确认 → 批量修改、脱敏、字符集修复各跑一次。浏览器自动化不可用时，改为通过 HTTP 逐项核对，并在记录中注明。

- [ ] **Step 5: 更新文档**：二期计划和《现场使用说明》（任务只在本次界面运行期间可见；发送任务号可用于 CLI `store --resume`；映射表的敏感性）。

- [ ] **Step 6: 全量验证并提交**
  Run: `mvn -B -ntp verify`
  Expected: BUILD SUCCESS，测试数为 405 项加上本批新增
  `git commit -m "feat: add send and batch pages with live task progress"`
