# dcm-knife 二期第二批：文件检查页 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 `dcmknife ui` 中加入“文件检查”页：浏览后端机器的文件，查看并搜索 tag 树，修改 tag，显示首帧缩略图，诊断并修复字符集。

**Architecture:** DICOM 逻辑放在 `knife-core`：新增缩略图服务和目录浏览，复用已有的 `DumpService`、`CharsetDiagnoser`、`EditService`、`CharsetFixer` 和 `BatchRewriter`。`knife-server` 新增 `FileApi`，把这些能力映射为 `/api/files/*`。`knife-ui` 改为两页的外壳，用 hash 切换“节点管理”和“文件检查”，不引入 vue-router。

**Tech Stack:** Java 21、dcm4che 5.36.0（新增 `dcm4che-imageio`）、Javalin 7.3.0、Vue 3.5 + Vite 8、JUnit 5 + AssertJ。

**Spec:** `docs/superpowers/specs/2026-12-11-dcm-knife-design.md`（§5.3 第 2 项、§5.5、§5.8；反目标“静默改坏原文件”）。上一批见 `docs/superpowers/plans/2026-12-11-dcm-knife-phase2-ui.md`。

## Global Constraints

- 所有修改默认写到新文件或输出目录；原地覆盖必须显式选择，并自动保留 `.bak` 备份（复用 `BatchRewriter` 的行为）。
- 失败必须给出中文原因和下一步建议：一律抛 `KnifeException`，由 `UiServer` 的异常处理转成 `{code, message, hint}`。
- 缩略图：dcm4che-imageio 解码首帧，应用文件自带的默认窗宽窗位，输出 PNG。未压缩和标准 JPEG 用纯 Java 解码。JPEG 2000、JPEG-LS 等压缩格式显示“此平台不支持该压缩格式预览”，不影响其他功能。
- 字符集修复的源编码限于 GB18030、GBK、`ISO 2022 IR 58`、UTF-8、ISO_IR 100；目标编码只能是 ISO_IR 192 或 GB18030（`CharsetFixer.checkCodes` 已校验）。
- 运行期不访问外网，前端资源打包进 `knife-server`。HTTP 只监听 127.0.0.1。现有 Host/Origin 校验和 `X-Dcmknife-Request` 头校验对新接口同样生效。
- 文件浏览针对运行后端的那台机器的文件系统。
- 不新增 CLI 命令，也不改变现有 CLI 的 JSON/JSONL 契约。新增的 `ErrorCode` 只追加，不改动已有值（schemas 不枚举错误码）。
- 代码风格：UTF-8、两空格缩进；DICOM 逻辑在 core，HTTP 映射在 server。

## Review Focus

1. **中文、空格路径**（如 `D:\现场 数据\张三.dcm`）经 URL 查询参数传给后端：必须能正确列目录、检查、出缩略图。`FileApiTest.handlesChineseAndSpacePaths` 覆盖。
2. **选中非 DICOM 文件或 0 字节文件**：页面显示“不是 DICOM 文件”及原因，不抛 500。`FileApiTest.inspectNotDicomReturns422` 覆盖。
3. **超大目录**（如接收目录下有 10 万个文件）：列表须截断在 2000 项并标记 `truncated`，不能卡住或撑爆内存。`FileBrowserTest.truncatesLargeDirectories` 覆盖。
4. **文件声明 ISO_IR 100 时把 PatientName 改成中文**：`EditService` 拒绝修改，提示先修复字符集；接口返回 400 和该提示，不写出文件。`FileApiTest.editRejectsUnrepresentableValue` 覆盖。
5. **输出目录就是原文件所在目录**：`BatchRewriter` 拒绝覆盖原文件；接口返回 400，原文件字节不变。`FileApiTest.editRefusesToOverwriteOriginal` 覆盖。

---

### Task 1: 缩略图服务（core）

**Files:**
- Modify: `pom.xml`（dependencyManagement 增加 `org.dcm4che:dcm4che-imageio:${dcm4che.version}`）
- Modify: `knife-core/pom.xml`（依赖 `dcm4che-imageio`）
- Modify: `knife-core/src/main/java/io/dcmknife/core/result/ErrorCode.java`（在 `TOO_MANY_FILES_FOR_JSON` 前追加两项）
- Create: `knife-core/src/main/java/io/dcmknife/core/image/ThumbnailService.java`
- Modify: `knife-cli/src/main/java/io/dcmknife/cli/Main.java`（`main` 开头在未设置时把 `java.awt.headless` 设为 `true`）
- Modify: `knife-dist/docs/THIRD-PARTY-NOTICES.md`（列出 dcm4che-image、dcm4che-imageio）
- Test: `knife-core/src/test/java/io/dcmknife/core/image/ThumbnailServiceTest.java`

**Interfaces:**
- Produces:
  - `ErrorCode.NO_PIXEL_DATA(1, "文件没有像素数据，无法生成缩略图", "这类文件（如结构化报告、KOS）本身不含图像")`
  - `ErrorCode.PREVIEW_UNSUPPORTED(1, "此平台不支持该压缩格式预览", "不影响查看 tag、修改和发送；需要预览时可先用其他工具解压缩")`
  - `public final class ThumbnailService`：`public static final int DEFAULT_SIZE = 256;`，以及 `public byte[] png(Path file, int maxSize)`，返回 PNG 字节。`maxSize` 必须在 32–1024，否则抛 `INVALID_ARGUMENT`。

- [ ] **Step 1: 写失败测试** `ThumbnailServiceTest`（`@TempDir Path dir`），用 `ImageIO.read(new ByteArrayInputStream(png))` 读回结果：
  - `rendersUncompressedFirstFrame`：`TestDicom.ct().write(...)`，`png(file, 256)` 读回宽高都是 8，因为原图比上限小时不放大。
  - `scalesDownToMaxSize`：`TestDicom.ct().set(Tag.Rows, VR.US, "512").set(Tag.Columns, VR.US, "300")`，像素数据替换为 `512*300*2` 字节，并设置 `WindowCenter=40`、`WindowWidth=400`。`png(file, 256)` 读回为 256×150。
  - `rendersBaselineJpeg`：用 JDK `ImageIO` 把 16×16 的 8 位灰度图编码成 JPEG，按 `UID.JPEGBaseline8Bit` 写成封装像素（`Fragments`：空偏移表 + 一个片段，`BitsAllocated=8`），读回 16×16。
  - `jpeg2000IsUnsupported`：用传输语法 `UID.JPEG2000` 和任意片段字节写入，断言抛出 `KnifeException`，`code() == PREVIEW_UNSUPPORTED`。
  - `missingPixelDataIsReported`：去掉 `PixelData` 后写入，断言 `NO_PIXEL_DATA`。
  - `notDicomIsReported`：写入文本文件，断言 `NOT_DICOM`。
  - `rejectsOutOfRangeSize`：`png(file, 16)` 抛 `INVALID_ARGUMENT`。

- [ ] **Step 2: 运行确认失败**
  Run: `mvn -B -ntp -pl knife-core test -Dtest=ThumbnailServiceTest`
  Expected: 编译失败（`ThumbnailService` 不存在）

- [ ] **Step 3: 实现 `ThumbnailService.png`**
  先用 `DicomFiles.probe` 判断：不是 DICOM 时抛 `NOT_DICOM`，原因放进 message。再用 `ImageIO.getImageReadersByFormatName("DICOM")` 取 `DicomImageReader`，`read(0, reader.getDefaultReadParam())` 读首帧（默认参数使用文件中的第一个 VOI 窗）。按最长边等比缩小到 `maxSize`，用 `RenderingHints.VALUE_INTERPOLATION_BILINEAR`，再用 `ImageIO.write(img, "png", out)` 输出。错误映射：文件没有 `PixelData` 时抛 `NO_PIXEL_DATA`；dcm4che 因找不到解码器抛出的异常（找不到 ImageReader 时的 `IIOException` / `UnsupportedOperationException`）转成 `PREVIEW_UNSUPPORTED`，message 中带传输语法 UID 和名称（`UID.nameOf`）；其他 `IOException` 转成 `IO_ERROR`。读完后务必 `dispose()` reader 并关闭流。

- [ ] **Step 4: 运行确认通过**
  Run: `mvn -B -ntp -pl knife-core test -Dtest=ThumbnailServiceTest`
  Expected: 7 tests PASS

- [ ] **Step 5: 提交**
  `git commit -m "feat: render first-frame PNG thumbnails in core"`

### Task 2: 目录浏览（core）

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/files/FileBrowser.java`
- Test: `knife-core/src/test/java/io/dcmknife/core/files/FileBrowserTest.java`

**Interfaces:**
- Produces:
  - `public record FileEntry(String name, String path, boolean directory, long size, Instant modified)`：`path` 为绝对路径；目录的 `size` 为 -1。
  - `public record Listing(String path, String parent, List<FileEntry> entries, boolean truncated)`：已经在文件系统根时 `parent` 为 null。
  - `public record Root(String label, String path)`
  - `public final class FileBrowser`：
    - `public static final int MAX_ENTRIES = 2000;`
    - `public FileBrowser(AppPaths paths)`
    - `public List<Root> roots()`：依次为 `("便携目录", paths.home())`、`("用户目录", user.home)`，以及 `FileSystems.getDefault().getRootDirectories()` 中的每个根（label 为根路径本身）。
    - `public Listing list(String path)`

- [ ] **Step 1: 写失败测试** `FileBrowserTest`：
  - `listsDirectoriesFirstThenNamesCaseInsensitive`：创建 `b.dcm`、`A.dcm`、目录 `z/`，断言顺序为 `z`、`A.dcm`、`b.dcm`；文件 `size` 为实际字节数，目录为 -1。
  - `truncatesLargeDirectories`：创建 2001 个空文件，断言 `entries().size() == 2000`、`truncated()` 为真。
  - `reportsParent`：子目录的 `parent` 等于其父目录的绝对路径。
  - `rejectsRelativePath`：`list("relative")` 抛 `INVALID_ARGUMENT`，message 含“绝对路径”。
  - `missingDirectoryIsFileNotFound`：不存在的路径抛 `FILE_NOT_FOUND`；路径是文件时抛 `INVALID_ARGUMENT`。
  - `rootsStartWithPortableAndUserHome`：前两个 label 依次为“便携目录”“用户目录”。

- [ ] **Step 2: 运行确认失败**
  Run: `mvn -B -ntp -pl knife-core test -Dtest=FileBrowserTest`
  Expected: 编译失败

- [ ] **Step 3: 实现 `FileBrowser`**
  用 `Files.newDirectoryStream` 读取全部条目名并排序（10 万个名称在内存中可以接受），只对排序后的前 2000 项读取属性。读单个条目属性失败时跳过该条目。目录本身无权限读取时（`AccessDeniedException`）抛 `IO_ERROR`，message 为“没有权限读取目录 <路径>”。

- [ ] **Step 4: 运行确认通过**
  Run: `mvn -B -ntp -pl knife-core test -Dtest=FileBrowserTest`
  Expected: 6 tests PASS

- [ ] **Step 5: 提交**
  `git commit -m "feat: add directory browsing for the UI"`

### Task 3: 文件接口（server）

**Files:**
- Create: `knife-server/src/main/java/io/dcmknife/server/FileApi.java`
- Modify: `knife-server/src/main/java/io/dcmknife/server/UiServer.java`（注册 `FileApi`；异常状态码映射新增 `FILE_NOT_FOUND -> 404`，`NOT_DICOM`、`NO_PIXEL_DATA`、`PREVIEW_UNSUPPORTED`、`SKIPPED_DICOMDIR -> 422`）
- Modify: `knife-server/pom.xml`（测试依赖：`knife-core` 的 `test-jar`；parent 没有通过 `<dependencies>` 继承 junit/assertj 时一并加上）
- Test: `knife-server/src/test/java/io/dcmknife/server/FileApiTest.java`

**Interfaces:**
- Consumes: Task 1 的 `ThumbnailService.png`，Task 2 的 `FileBrowser`，以及已有的 `DumpService.dump(Path, DumpOptions)`、`EditService.run(EditRequest, EventSink)`、`CharsetFixer.fix`/`checkCodes`、`CharsetCandidates.normalize`、`BatchRewriter.run(Target, Transform, EventSink)`、`FileWriteSupport.backupPath(Path)`、`TagPath.parse`。
- Produces（HTTP 契约，Task 4 的前端依赖这些）：
  - `GET /api/files/roots` → `Root[]`
  - `GET /api/files?path=<绝对路径>` → `Listing`
  - `GET /api/files/inspect?path=` → `DumpResult`，按 `new DumpOptions(0, true)` 生成：值不截断，带 `charset` 报告。
  - `GET /api/files/thumbnail?path=&size=` → `image/png`；不传 `size` 时为 `ThumbnailService.DEFAULT_SIZE`。
  - `POST /api/files/edit`，请求体 `{"path","sets":{"<tagPath>":"<值>"},"deletes":["<tagPath>"],"outputDir","inPlace"}` → `RewriteResult`
  - `POST /api/files/charset-fix`，请求体 `{"path","from","to","outputDir","inPlace"}` → `RewriteResult`
  - `record RewriteResult(String input, String output, String backup)`：`backup` 只在原地修改时非空。

- [ ] **Step 1: 写失败测试** `FileApiTest`：`@TempDir Path home, data`；用 `UiServer.start(AppPaths.resolve(home, null), 0)` 启动，HTTP 辅助方法照搬 `UiCommandTest.send`（带 `X-Dcmknife-Request: 1`），查询参数用 `URLEncoder.encode(path, UTF_8)` 编码。
  - `listsRootsAndDirectory`：`roots[0].label == "便携目录"`；列 `data` 目录能看到写入的 `a.dcm`。
  - `handlesChineseAndSpacePaths`：在 `data/现场 数据/张三.dcm` 写入 CT 文件，list、inspect、thumbnail 都返回 200，thumbnail 的 `Content-Type` 为 `image/png`。
  - `inspectReturnsUntruncatedTreeAndCharset`：写入 `PatientName` 为 100 个字符 `A` 的文件，`dataset` 中 `(0010,0010)` 的值长度为 100；带 `charset.verdict` 字段。
  - `inspectNotDicomReturns422`：文本文件返回 422，`code == "NOT_DICOM"`；不存在的路径返回 404。
  - `thumbnailUnsupportedReturns422`：JPEG 2000 文件返回 422，`code == "PREVIEW_UNSUPPORTED"`，message 为“此平台不支持该压缩格式预览”。
  - `editWritesNewFileByDefault`：`sets {"(0010,0020):LO":"NEW1"}`，`outputDir = data/out`，返回 200，`output` 等于 `data/out/a.dcm`；新文件的 PatientID 为 `NEW1`，原文件字节不变。
  - `editRefusesToOverwriteOriginal`：`outputDir` 设为原文件所在目录，返回 400，原文件字节不变。
  - `editInPlaceKeepsBackup`：`inPlace:true`，`backup` 为 `a.dcm.bak` 且该文件存在，原文件已修改。
  - `editRejectsUnrepresentableValue`：文件声明 `ISO_IR 100`，设置 `PatientName` 为“张三”，返回 400，message 含 “charset fix”，输出目录中没有文件。
  - `charsetFixRewritesAsUtf8`：`TestDicom.writeRawText(file, "ISO_IR 100", Tag.PatientName, VR.PN, "张三".getBytes("GB18030"))`，请求 `from:"gb18030", to:"utf8"`；输出文件的 SpecificCharacterSet 为 `ISO_IR 192`，PatientName 为“张三”。
  - `charsetFixRejectsUnknownTarget`：`to:"latin1"` 返回 400。
  - `mutatingRequestsNeedUiHeader`：不带 `X-Dcmknife-Request` 的 POST `/api/files/edit` 返回 403。

- [ ] **Step 2: 运行确认失败**
  Run: `mvn -B -ntp -pl knife-server -am test -Dtest=FileApiTest -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: 编译失败（`FileApi` 不存在）

- [ ] **Step 3: 实现 `FileApi`**
  构造为 `FileApi(AppPaths paths)`，提供 `void register(JavalinConfig cfg)`，与 `UiServer` 中节点路由的写法一致；`UiServer` 的 `body(...)` 改为包内可见以便复用。路径参数先判断 `Path.isAbsolute()`，否则抛 `INVALID_ARGUMENT`（“请使用绝对路径”）。edit 和 charset-fix 都只针对单个文件：先确认路径是普通文件，否则抛 `FILE_NOT_FOUND` 或 `INVALID_ARGUMENT`。然后构造 `new BatchRewriter.Target(List.of(file), outputDir, inPlace)`；原地修改时，在调用前用 `FileWriteSupport.backupPath(file)` 预先算出 `backup`。用收集型 `EventSink` 捕获 `file_done` 事件中的 `output`。`BatchSummary` 有失败或跳过时，取第一条 `FileFailure` 抛 `KnifeException(ErrorCode.valueOf(code), message)`。edit 的 `sets` 和 `deletes` 用 `TagPath.parse` 解析，`sets` 保持请求中的顺序（`LinkedHashMap`）。

- [ ] **Step 4: 运行确认通过，并回归 UI 命令测试**
  Run: `mvn -B -ntp -pl knife-server,knife-cli -am test -Dtest=FileApiTest,UiCommandTest -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: 全部 PASS

- [ ] **Step 5: 提交**
  `git commit -m "feat: expose file inspection, thumbnail, edit and charset fix APIs"`

### Task 4: 文件检查页（ui）与文档

**Files:**
- Create: `knife-ui/src/NodesPage.vue`（从 `App.vue` 原样搬出节点页的 script 和 main 内容）
- Create: `knife-ui/src/FilesPage.vue`
- Create: `knife-ui/src/api.js`（`request(path, method, data)`：带 `X-Dcmknife-Request` 头；失败时抛出 `Error`，`message` 为服务端 message，`hint` 挂在 error 上）
- Modify: `knife-ui/src/App.vue`（只保留顶栏和导航：按 `location.hash` 在 `#/nodes`（默认）和 `#/files` 间切换）
- Modify: `knife-ui/src/style.css`
- Modify: `knife-cli/src/test/java/io/dcmknife/cli/UiCommandTest.java`
- Modify: `docs/superpowers/plans/2026-12-11-dcm-knife-phase2-ui.md`（把“文件检查、缩略图、字符集诊断与修复”移到已交付，并链接本计划）
- Modify: `knife-dist/docs/现场使用说明.md`（新增“文件检查”一节）

**Interfaces:**
- Consumes: Task 3 的全部 HTTP 契约。

页面布局按 spec §5.3：左侧文件浏览器，中间 tag 树，右侧缩略图和字符集诊断。
- **左栏**：根目录下拉框（`/api/files/roots`）、当前路径输入框（回车跳转）、“上一级”按钮、条目列表（目录在前；`truncated` 时提示“只显示前 2000 项，请输入更具体的路径”）。点文件即检查。
- **中栏 tag 树**：搜索框按 tag、关键字、值做不区分大小写的过滤，命中项的祖先序列保持展开。序列可折叠。每行显示 tag、关键字、VR、值或 `bulkData` 说明。可编辑的条件：`vr` 不在 `SQ/OB/OW/OF/OD/OL/OV/UN` 中，且没有 `bulkData`。编辑时多值用 `\` 连接；修改和删除先放进待提交列表，不立即写盘。tag 路径由节点拼出，形如 `(0040,0275)[0].(0032,1060):SH`；叶子始终带 `:VR`，删除项不带。
- **右栏**：缩略图 `<img src="/api/files/thumbnail?path=...">`，加载失败时请求同一地址并显示返回 JSON 中的 message 和 hint。下面是字符集诊断：声明、结论（`messageZh`）、每个字段在各候选编码下的解码对照表，`validIn` 中的编码高亮显示。“修复”区：源编码默认 `suggested`，目标编码在 `utf8`/`gb18030` 中选，调用 charset-fix。
- **写出设置**（编辑和修复共用）：输出目录默认是 `<文件所在目录>/dcmknife-out`，可修改；“原地修改（保留 .bak 备份）”复选框默认不勾选，勾选后提交按钮文字变为“原地修改并备份”。成功后显示输出路径，并提供“打开输出文件”，即检查新文件。

- [ ] **Step 1: 在 `UiCommandTest.servesNodeWorkflowAndSharesCliConfiguration` 中补断言**：从首页 HTML 取出 `/assets/*.js` 地址并 GET，断言 JS 中含“文件检查”和“/api/files/inspect”。运行确认失败：
  Run: `mvn -B -ntp -pl knife-cli -am test -Dtest=UiCommandTest -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: FAIL（JS 中没有“文件检查”）

- [ ] **Step 2: 按上述布局实现 `api.js`、`NodesPage.vue`、`FilesPage.vue`、`App.vue`**；节点页行为保持不变。

- [ ] **Step 3: 构建并运行测试**
  Run: `mvn -B -ntp -pl knife-cli -am test -Dtest=UiCommandTest,FileApiTest -Dsurefire.failIfNoSpecifiedTests=false`
  Expected: PASS

- [ ] **Step 4: 手动验证**：运行 `dcmknife ui`（或在 IDE 中运行 `Main ui --home <临时目录>`），在浏览器中走一遍：浏览到含中文路径的 CT 文件 → 搜索 PatientName → 改 PatientID 写出到 `dcmknife-out` → 打开输出文件确认 → 对 GB18030 字节、声明为 ISO_IR 100 的文件执行修复 → 查看缩略图和 JPEG 2000 的不支持提示。浏览器自动化不可用时，在交付记录中注明“未做页面直接验证”。

- [ ] **Step 5: 更新文档**：二期计划和《现场使用说明》（说明默认写到 `dcmknife-out`、原地修改会保留 `.bak`、哪些压缩格式不能预览）。

- [ ] **Step 6: 全量验证并提交**
  Run: `mvn -B -ntp verify`
  Expected: BUILD SUCCESS，测试数为上一批的 372 项加上本批新增
  `git commit -m "feat: add file inspection page with tag editing, thumbnails and charset repair"`
