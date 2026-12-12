# 第三阶段：QR SCP（含本地索引）实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 对本地目录建立 SQLite 索引，提供响应 C-FIND/C-MOVE/C-GET 的 QR SCP，命令行（`scp qr`）和界面（模拟服务页第三张卡片）都能启动。

**Architecture:** `knife-core` 新增 `io.dcmknife.core.qr` 包：`QrIndex` 负责 `data/index.db` 的增量索引，`QrQuery` 在索引上做分层匹配和获取定位，`QrScp` 继承 `ScpBase`，注册 C-FIND/C-MOVE/C-GET 服务。Storage SCP 收图后同步写入索引。CLI 和 knife-server 只负责参数解析和展示。

**Tech Stack:** Java 21、dcm4che 5.36.0、xerial `sqlite-jdbc` 3.55.0.0、picocli、Javalin、Vue 3。

**Spec:** [总体设计](../specs/2026-12-11-dcm-knife-design.md) §2（目标 4、反目标）、§5.7、§5.11、§5.12。基线 `0edace9`。

## Global Constraints

- 索引使用 SQLite（xerial `sqlite-jdbc`），数据库文件为 `data/index.db`，开启 WAL 模式，以便 Storage SCP 写入时同时可查询。
- 增量更新：按文件路径、大小和修改时间判断变化，只重新解析有变化的文件。解析时只读文件头，跳过像素数据。
- 默认索引目录就是 Storage SCP 的接收目录（`AppPaths.received()`）。
- C-MOVE 的目标 AE 从节点配置（`NodeStore`）中解析。
- 打包时按平台把原生库预先放进 `lib/native/`，启动脚本用 `-Dorg.sqlite.lib.path` 指向该目录，运行期不写临时目录。
- 规模：1,000–100,000 个文件；10 万个文件首次索引目标 30 分钟以内，界面和命令行都能看到进度。
- 失败信息要有中文原因和建议；CLI 退出码、JSON/JSONL 结构化 stdout 与 stderr 诊断分离保持不变。
- 界面监听器只绑定 127.0.0.1；远程模式下路径受 `FileScope` 限制。

## 我做的决定（可推翻）

- **单表索引**：表 `instance(path PK, root, size, mtime, patient_id, study_iuid, series_iuid, sop_iuid, sop_cuid, ts, header BLOB)`，`header` 为去掉像素数据后的数据集（显式 VR 小端编码，超过 64 KiB 的单个值丢弃）。分层查询从该层级的一个代表实例取属性，不另建患者/检查/序列表。`root` 列区分多个被索引目录，查询只看当前根目录。另有 `meta(key PK, value)` 存 schema 版本。
- **匹配方式**：上级唯一键（PatientID、Study/Series/SOP Instance UID，支持反斜杠分隔的 UID 列表）用 SQL 预筛，其余键在 Java 中用 `Attributes.matches(keys, true, false)` 匹配（与 MWL SCP 一致）。只匹配该层级支持的属性（见 Task 2 的 `QrLevel`），不支持的键返回空值。
- **计算属性**：支持 `NumberOfPatientRelatedStudies/Series/Instances`、`NumberOfStudyRelatedSeries/Instances`、`ModalitiesInStudy`、`NumberOfSeriesRelatedInstances`。
- **生产节点保护**：C-MOVE 目标解析到 `production=true` 的节点时返回 0xA801，并给出中文说明；本版本不提供放行开关（对应反目标“误发到生产 PACS”）。同一 AE 对应多个 host/port 不同的节点时同样返回 0xA801，提示 AE 冲突。
- **端口**：`Settings` 新增 `qrScpPort`，默认 11114；旧配置文件缺少该字段时使用默认值。
- **Storage 同步写入**：`scp store` 默认同时更新索引（`--no-index` 关闭）；界面中的 Storage 监听器总是更新索引。只追加或替换本次收到的文件，不触发全量扫描。
- **CLI 运行期新增文件**：`scp qr` 只在启动时同步一次；运行期间只能看到 Storage SCP 同步写入的文件。界面提供“重新索引”按钮。

## Review Focus

1. **索引期间被 Storage 同时写入**（两个进程或同一进程的两个线程）：不能出现 `SQLITE_BUSY` 导致收图失败。连接设置 `busy_timeout=5000`，Task 1 增加并发写入测试。
2. **目录中混有非 DICOM 文件、损坏文件、0 字节文件或 `.part` 临时文件**：跳过并计入 `failed`/`skipped`，不中断索引。Task 1 测试覆盖。
3. **索引后文件被删除或修改**：再次同步时删除对应行或重新解析。获取时文件已不存在的，记为失败子操作，不影响其他实例。Task 1、Task 3 测试覆盖。
4. **中文患者姓名（GB18030 / ISO_IR 192）**：查询键与索引头字符集不同时仍能匹配，返回值带正确的 SpecificCharacterSet。Task 2 测试覆盖。
5. **C-GET 请求方没有协商某个 SOP 类，或目标不接受存储的传输语法**：对应子操作失败（0xA702/0xB000 语义），其余继续，最终响应计数正确。Task 3 测试覆盖。

---

### Task 1: 增量索引 `QrIndex`

**Files:**
- Modify: `pom.xml`（`dependencyManagement` 增加 `org.xerial:sqlite-jdbc:3.55.0.0`）、`knife-core/pom.xml`
- Modify: `knife-core/src/main/java/io/dcmknife/core/config/AppPaths.java`（新增 `Path indexDb()` → `data/index.db`）
- Create: `knife-core/src/main/java/io/dcmknife/core/qr/QrIndex.java`、`IndexProgress.java`、`IndexedInstance.java`
- Test: `knife-core/src/test/java/io/dcmknife/core/qr/QrIndexTest.java`

**Interfaces:**
- Produces:
  - `public final class QrIndex implements AutoCloseable`
    - `static QrIndex open(Path dbFile)`：建库或升级 schema，开启 WAL 和 `busy_timeout=5000`。打开失败抛 `KnifeException(IO_ERROR)`，附中文提示。
    - `IndexProgress sync(Path root, Consumer<IndexProgress> listener, BooleanSupplier cancelled)`：root 先取 `toRealPath()`，每 500 个文件一个事务，每个事务提交后回调一次，返回最终计数。
    - `void put(Path root, Path file)`：单文件增量（Storage SCP 用），失败只记日志不抛出。
    - `long count(Path root)`
    - `Connection connection()`：仅包内使用，供 `QrQuery` 读取。
  - `public record IndexProgress(long scanned, long indexed, long unchanged, long removed, long failed, long elapsedMs, boolean done)`
  - `public record IndexedInstance(Path path, String sopClassUid, String sopInstanceUid, String transferSyntaxUid)`

- [ ] **Step 1: 写失败测试** `QrIndexTest`（`@TempDir`，用 `TestDicom` 生成数据）：
  - `firstSyncIndexesAllDicomAndSkipsOthers`：3 个 CT + 1 个文本文件 + 1 个 0 字节文件 + 1 个 `x.dcm.part` → `indexed=3, failed=2`（`.part` 不计入扫描），`count(root)==3`。
  - `secondSyncOnlyReparsesChanged`：再次同步得 `unchanged=3, indexed=0`；改写其中 1 个文件（大小变化）→ `indexed=1, unchanged=2`；删除 1 个 → `removed=1`。
  - `headerExcludesPixelData`：读回 `header` 不含 `Tag.PixelData`，并保留 `PatientName`。
  - `concurrentPutDuringSync`：一个线程 `sync`，另一个线程循环 `put` 20 个新文件，两边都不抛异常，最终 `count==23`。
  - `progressReportedPerBatch`：1,200 个文件时至少回调 3 次，最后一次 `done=true`。
  - `cancelStopsBetweenBatches`：第一批后 `cancelled` 返回 true，返回值 `done=false`，已提交的行保留。
- [ ] **Step 2: 运行** `mvn -pl knife-core -am test -Dtest=QrIndexTest`，期望编译失败。
- [ ] **Step 3: 实现**：遍历用 `DicomFiles.walk`；解析用 `DicomInputStream` + `setIncludeBulkData(NO)` + `readDatasetUntilPixelData()`；先查出该 root 已有的 `(path,size,mtime)` 映射，比较后决定解析还是跳过；同步结束时删除本次没见到的路径。
- [ ] **Step 4: 运行测试**，期望 PASS。
- [ ] **Step 5: 提交** `feat: add incremental SQLite index for local QR`

### Task 2: 分层查询与获取定位 `QrQuery`

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/qr/QrLevel.java`、`QrModel.java`、`QrQuery.java`
- Test: `knife-core/src/test/java/io/dcmknife/core/qr/QrQueryTest.java`

**Interfaces:**
- Consumes: `QrIndex.connection()`、`IndexedInstance`
- Produces:
  - `public enum QrModel { PATIENT_ROOT, STUDY_ROOT }`，含 `static QrModel ofFind(String cuid)`、`ofMove(String cuid)`、`ofGet(String cuid)`
  - `enum QrLevel { PATIENT, STUDY, SERIES, IMAGE }`，每级有 `int[] tags()`（支持匹配和返回的属性）和 `int uniqueKey()`
  - `public final class QrQuery`
    - `QrQuery(QrIndex index, Path root)`
    - `Stream<Attributes> find(QrModel model, Attributes keys)`：校验 `QueryRetrieveLevel` 和上级唯一键（Patient Root 的 STUDY 需要 PatientID，两种模型的 SERIES 需要 StudyInstanceUID，IMAGE 需要 SeriesInstanceUID），不满足时抛 `DicomServiceException(0xA900 IdentifierDoesNotMatchSOPClass)`，并带中文 `ErrorComment`。
    - `List<IndexedInstance> locate(QrModel model, Attributes keys)`：按该级唯一键（支持 UID 列表）找出全部实例。

- [ ] **Step 1: 写失败测试** `QrQueryTest`，合成两位患者、三个检查（其中一个 MR、两个 CT）、共 6 个实例：
  - `patientLevelWildcardAndCounts`：`PatientName="ZHANG*"` 返回 1 条，`NumberOfPatientRelatedStudies=2`。
  - `studyRootStudyLevelDateRange`：`StudyDate="20260101-20260630"` 只返回范围内的检查，`ModalitiesInStudy` 为 `CT`。
  - `seriesRequiresStudyUid`：SERIES 级缺少 StudyInstanceUID → `DicomServiceException` 状态 0xA900。
  - `imageLevelReturnsSopUids`：给出 Study+Series UID，返回 2 条，含 `SOPClassUID`、`InstanceNumber`。
  - `chinesePatientNameMatchesAcrossCharsets`：索引文件为 `ISO_IR 192`、姓名 `张三`；键使用 `GB18030` 编码同一姓名 → 匹配 1 条，返回 `SpecificCharacterSet` 为 `ISO_IR 192`。
  - `unsupportedKeyReturnedEmpty`：STUDY 级带 `BodyPartExamined` 键，不参与过滤，返回空值。
  - `locateUidList`：STUDY 级 `StudyInstanceUID="1.2\1.3"` 定位两项检查的全部实例；PATIENT 级按 PatientID 定位该患者全部实例。
- [ ] **Step 2: 运行**，期望失败。
- [ ] **Step 3: 实现**：SQL 用代表行查询（`GROUP BY` 该级唯一键取 `min(rowid)`），计算属性用同一查询的 `COUNT(DISTINCT ...)` 和 `group_concat(DISTINCT modality)`（模态从 header 解析，或在 Task 1 的表中加 `modality` 列，由实现者决定）。返回前用 `addSelected(match, keys)` 裁剪，补上 `QueryRetrieveLevel` 和 `SpecificCharacterSet`。
- [ ] **Step 4: 运行测试**，期望 PASS。
- [ ] **Step 5: 提交** `feat: add hierarchical matching and retrieve lookup over the QR index`

### Task 3: `QrScp` 服务端

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/qr/QrScp.java`、`QrScpOptions.java`、`MoveDestinations.java`
- Modify: `knife-core/src/main/java/io/dcmknife/core/scp/StorageScp.java`（构造函数增加可空的 `QrIndex`，`file_stored` 之后调用 `index.put(root, path)`）
- Modify: `knife-core/src/main/java/io/dcmknife/core/config/Settings.java`、`SettingsStore.java`（`qrScpPort`，默认 11114）
- Test: `knife-core/src/test/java/io/dcmknife/core/qr/QrScpIT.java`、`MoveDestinationsTest.java`

**Interfaces:**
- Consumes: `QrIndex`、`QrQuery`、`ScpBase`、`NodeStore`
- Produces:
  - `public record QrScpOptions(String aet, String bindHost, int port, Path dir, Set<String> acceptCallingAets)`（null 规范化方式同 `StorageScpOptions`）
  - `public QrScp(QrScpOptions opts, QrIndex index, MoveDestinations destinations, EventSink events, DiagnosisStore store)`。`start()` 先 `sync` 再监听，同步进度发 `index_progress` 事件（字段同 `IndexProgress`）；`startedData()` 包含 `dir` 和 `indexed`。
  - 事件：`qr_query {callingAet, model, level, keys, matches}`、`qr_retrieve {callingAet, op: "C-MOVE"|"C-GET", destination, instances, completed, failed, warning}`
  - `public final class MoveDestinations`：`MoveDestinations(NodeStore store)`，`Node resolve(String aet) throws DicomServiceException`，每次调用重新读取节点表；找不到时抛 0xA801；匹配到生产节点或 AE 冲突时抛 `DicomServiceException(0xA801)` 并附中文 `ErrorComment`。
  - `StorageScp(StorageScpOptions opts, EventSink events, DiagnosisStore store, QrIndex index)`，原三参构造保留，等价于 `index=null`。

- [ ] **Step 1: 写失败测试** `QrScpIT`：在 `@TempDir` 中放 3 个合成实例，启动 `QrScp`（port 0），SCU 端复用核心的 `FindService`/`RetrieveService`：
  - `findAllLevelsStudyRootAndPatientRoot`：两种模型四级查询的结果条数和 UID 正确。
  - `moveToStorageScpWritesFiles`：节点表中登记 `DEST` 指向本机 `StorageScp`，对检查发起 C-MOVE → `completed=3`，接收目录中出现 3 个文件。
  - `moveUnknownDestinationReturnsA801`、`moveToProductionNodeRefused`（0xA801，`ErrorComment` 含“生产”）。
  - `getOnSameAssociation`：C-GET 一个序列 → 收到 2 个文件；请求方只协商 CT 存储类、其中 1 个为 MR 时 → `completed=2, failed=1`。
  - `missingFileCountsAsFailedSubOperation`：索引后删除 1 个文件再 C-MOVE → `failed=1`，其余成功。
  - `storageScpUpdatesIndex`：带索引的 `StorageScp` 收到 1 个文件后，不重新同步，`QrScp` 的 C-FIND 就能查到。
  - `cancelDuringMove`：沿用 `TestRetrieveScp` 的思路，C-CANCEL 后最终状态为 0xFE00。
  - `MoveDestinationsTest`：AE 不区分前后空格，冲突和生产节点分别报错。
- [ ] **Step 2: 运行** `mvn -pl knife-core -am verify -Dit.test=QrScpIT -Dtest=MoveDestinationsTest`，期望失败。
- [ ] **Step 3: 实现**：C-FIND 用 `BasicCFindSCP` + `BasicQueryTask`（写法同 `MwlScp`）；C-MOVE/C-GET 用 `BasicCMoveSCP`/`BasicCGetSCP` + `BasicRetrieveTask<InstanceLocator>`，`createDataWriter` 用 `IncludeBulkData.URI` 读文件，内存与文件大小无关。C-MOVE 的子关联按实例的 SOP 类和传输语法提出表现上下文（并附隐式 VR 小端），以 QR SCP 自己的 AE 作为 calling AE。传输上下文注册 Patient Root / Study Root 的 FIND、MOVE、GET 共 6 个 SOP 类，C-GET 还需要 SCU 角色的存储能力 `"*"`。
- [ ] **Step 4: 运行测试**，期望 PASS。
- [ ] **Step 5: 提交** `feat: add QR SCP serving C-FIND, C-MOVE and C-GET from the local index`

### Task 4: 命令行 `scp qr` 与 `scp store` 同步索引

**Files:**
- Modify: `knife-cli/src/main/java/io/dcmknife/cli/commands/ScpCommand.java`（新增 `Qr` 子命令；`Store` 增加 `--no-index`）
- Modify: `knife-cli/src/main/java/io/dcmknife/cli/text/ScpTextView.java`（文本模式打印 `index_progress`、`qr_query`、`qr_retrieve`）
- Modify: `knife-cli/src/main/resources/schemas/scp.events.schema.json`、`scp.result.schema.json`（summary 增加可选 `indexed`）
- Modify: `CapabilitiesCommand`（如有命令清单）
- Test: `knife-cli/src/test/java/io/dcmknife/cli/ScpQrCommandTest.java`；`AllCommandsContractTest` 增加用例

**Interfaces:**
- Consumes: `QrScp`、`QrIndex.open(paths.indexDb())`、`MoveDestinations`、`Settings.qrScpPort()`
- Produces: `dcmknife scp qr [--aet] [--port] [--bind] [--dir <目录，默认 data/received>] [--accept-calling]... [--reindex-only] + ExitOptions`。`--reindex-only` 只同步索引并输出 `IndexProgress` 结果后退出（Agent 可用来预建索引）。

- [ ] **Step 1: 写失败测试** `ScpQrCommandTest`：
  - `reindexOnlyJson`：`scp qr --reindex-only --dir <3 个文件> --format json` 退出码 0，`result.indexed==3`。
  - `serveJsonlEmitsIndexProgressThenStarted`：`--port 0 --bind 127.0.0.1 --duration 2 --format jsonl`，事件顺序为 `index_progress`…`scp_started`…`result`，均通过 schema 校验。
  - `missingDirIsFileNotFound`：退出码与现有 `FILE_NOT_FOUND` 一致，带中文 hint。
  - `storeNoIndexFlag`：`scp store --no-index` 收图后 `index.db` 中没有对应行；不带该参数时有。
  - `AllCommandsContractTest` 增加 `scp qr reindex-only json` 和 `scp qr serve jsonl` 两个用例。
- [ ] **Step 2: 运行** `mvn -pl knife-cli -am test -Dtest=ScpQrCommandTest,AllCommandsContractTest,OutputContractTest`，期望失败。
- [ ] **Step 3: 实现**：结构同 `Mwl`/`Store`，复用 `withFirewallCheck`、`runWithShutdownHook`。`--reindex-only` 的 result 为 `IndexProgress`，并在 `scp.result.schema.json` 的 `oneOf` 中加入它。
- [ ] **Step 4: 运行测试**，期望 PASS。
- [ ] **Step 5: 提交** `feat: add scp qr command and keep the index in sync from scp store`

### Task 5: 界面 QR 卡片

**Files:**
- Modify: `knife-server/src/main/java/io/dcmknife/server/ScpApi.java`（第三个监听器 `qr`；Storage 监听器把收到的文件写入共享的 `QrIndex`；新增 `POST /api/scp/qr/reindex`）
- Modify: `knife-server/src/main/java/io/dcmknife/server/UiServer.java`（创建并关闭唯一的 `QrIndex`）
- Modify: `knife-ui/src/ScpPage.vue`、`knife-ui/src/ScpPanel.vue`（`kind="qr"`：目录输入、索引进度条、“重新索引”按钮，事件标签补 `index_progress`、`qr_query`、`qr_retrieve`）
- Test: `knife-server/src/test/java/io/dcmknife/server/ScpApiQrTest.java`；`RemoteUiTest` 增加 `/api/scp/qr` 未登录 401

**Interfaces:**
- Consumes: `QrScp`、`QrIndex`、`MoveDestinations`
- Produces: `GET /api/scp/qr` 返回的快照在现有 `Snapshot` 上增加 `index: IndexProgress|null`；`POST /api/scp/qr/start {aet, port, path}`；`POST /api/scp/qr/stop`；`POST /api/scp/qr/reindex`，运行中返回 409（中文 message）。

- [ ] **Step 1: 写失败测试** `ScpApiQrTest`：
  - `startIndexesThenServesFind`：目录内 2 个文件，start 后轮询 `index.done==true`，用 `FindService` 查到 2 个实例。
  - `storeListenerFeedsIndex`：同时启动 store 和 qr（同一目录），向 store 发送 1 个文件后，qr 的 C-FIND 结果为 3 个。
  - `reindexWhileRunningIs409`、`remoteScopeDenied`（远程模式下目录不在共享目录内时返回 403）。
- [ ] **Step 2: 运行** `mvn -pl knife-server -am test -Dtest=ScpApiQrTest,RemoteUiTest`，期望失败。
- [ ] **Step 3: 实现**：索引同步在后台线程执行，`start` 立即返回快照，进度通过快照的 `index` 字段暴露（前端已有每秒轮询）。界面上目录默认取 `scope.defaultPath(paths.received(), "received")`。
- [ ] **Step 4: 运行测试**，期望 PASS；用 Edge 回环验证：启动 Storage 和 QR，从查询页对 QR 节点做四级查询，C-GET 回本机。
- [ ] **Step 5: 提交** `feat: add QR simulator card with index progress to the UI`

### Task 6: 打包、规模验收与说明

**Files:**
- Modify: `knife-dist/pom.xml`（`maven-dependency-plugin` 的 `unpack` 把 `org/sqlite/native/Windows/x86_64/**` 和 `Linux/x86_64/**` 解到 `target/native-<平台>`）、`src/assembly/win-x64.xml`、`linux-x64.xml`（放入 `lib/native/`）
- Modify: `knife-dist/launcher/dcmknife`、`dcmknife.cmd`（增加 `-Dorg.sqlite.lib.path="$DK_HOME/lib/native"`）
- Modify: `knife-dist/scripts/smoke.sh`、`smoke.cmd`（`scp qr --reindex-only` 一次，并断言系统临时目录中没有新增 `sqlite-*` 文件）
- Modify: `knife-dist/docs/现场使用说明.md`（新增 §2.2.11 “在界面中模拟 QR 服务”和 §2.11 “模拟 PACS 查询/获取：scp qr”）、`THIRD-PARTY-NOTICES.md`（sqlite-jdbc，Apache-2.0）
- Create: `knife-core/src/test/java/io/dcmknife/core/qr/QrIndexScaleIT.java`（`@Tag("scale")`）

- [ ] **Step 1:** `QrIndexScaleIT`：生成 100,000 个小文件（1,000 个检查 × 100 个实例，像素 8×8），首次 `sync` 记录耗时并断言小于 30 分钟；第二次 `sync` 全部 `unchanged`，耗时小于首次的 1/5；STUDY 级查询小于 2 秒。运行：`mvn -pl knife-core verify -Pscale -Dit.test=QrIndexScaleIT`，把实测数值写入下方验证记录。
- [ ] **Step 2:** 构建 `mvn -Pdist -DskipTests package`，解压 win-x64 包，运行 `smoke.cmd`；在 WSL 或 Linux 上运行 `smoke.sh`。
- [ ] **Step 3:** 运行 `mvn -B -ntp verify`，全部通过。
- [ ] **Step 4: 提交** `build: ship sqlite native libs in lib/native and document scp qr`

## 验证记录

- `mvn -B -ntp verify`（Git Bash，Windows 11）：knife-core 单元 234、集成 62，knife-server 55，knife-cli 147，全部通过，无跳过。
- 规模（`-Pscale`，`-Xmx256m`，NVMe 笔记本）：生成 100,000 个合成 CT 用时 448 秒；首次索引 115 秒；再次同步（全部未变）8.8 秒；STUDY 级日期范围查询 154 ms，返回 84 条。
- 打包：`mvn -Pdist -DskipTests package` 后 `smoke.cmd`（win-x64）与 Docker `eclipse-temurin:21-jre` 中的 `smoke.sh`（linux-x64）均输出 SMOKE OK。另做反向验证：不带 `-Dorg.sqlite.lib.path` 时 Windows 在 TMP 中留下 `sqlite-*.dll`、Linux 的 `/proc/<pid>/maps` 指向 `/tmp/sqlite-*.so`；经启动脚本运行时均从 `lib/native` 加载。
- 界面：Chrome 扩展未连接，未做浏览器内的视觉检查。改为在运行中的 `dcmknife ui` 上调用页面使用的同一组接口：启动 Storage（DEST）和 QR，经“查询与获取”接口对 QR 做 STUDY 查询得到 2 个检查，C-MOVE 3/3 到 DEST，C-GET 2/2，QR 卡片事件记录显示对应的“获取”条目。
- 未做：真实 PACS/第三方设备对本 QR SCP 的互操作验收（如 DCMTK findscu/movescu）。
