# JPEG XL 无损压缩 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 新增 `dcmknife transcode`，把 DICOM 文件无损压缩为 JPEG XL，逐文件核对像素，并在命令行、网页和 MCP 中可用。

**Architecture:** `BatchRewriter` 增加按文件处理的入口，复用遍历、备份、事件和停止逻辑。`TranscodeService` 负责跳过规则和流程，编解码经 `LosslessCodec` 接口注入，正式实现 `JxlCodec` 用 dcm4che `Transcoder` 压缩、用 DICOM `ImageReader` 逐帧比对。

**Tech Stack:** Java 21、dcm4che 5.36.0（`dcm4che-imageio`，打包时加 `dcm4che-imageio-opencv`）、picocli、Javalin、Vue 3、Python 冒烟脚本。

**Spec:** `docs/superpowers/specs/2026-12-18-transcode-jxl-design.md`

## Global Constraints

- 用户可见文字和代码注释用中文；`ErrorCode` 只追加，不改已有名字。
- 目标传输语法 `1.2.840.10008.1.2.4.110`（`UID.JPEGXLLossless`）；`--to` 唯一取值 `jxl-lossless`。
- 只写新目录，`-o` 必填，没有 `--in-place`；保留 SOP Instance UID；像素不一致不留输出。
- 编解码库不在 `mvn verify` 的类路径上：单元测试用假的 `LosslessCodec`，真实编解码只在发行包冒烟测试中验证。
- 不新增依赖，不改 `jlink.modules`。

## Review Focus

1. 输出位置已有同名文件且本次压缩失败：原有文件保持不变，不产生 `.bak`（Task 1）。
2. RGB 且 `PlanarConfiguration=1`、多帧：正常压缩，输出标记为 RGB（Task 5）。
3. 未使用的高位带有旧式叠加层数据（`BitsStored=12`，第 15 位有值）：试验中还原不一致，必须报失败而不是写出（Task 5）。
4. 序列内的图标图像也有 `PhotometricInterpretation`：只改顶层（Task 2）。
5. 缺少原生库时第一次抛 `UnsatisfiedLinkError`，之后抛 `NoClassDefFoundError`：两种都报 `CODEC_UNAVAILABLE`（Task 2、5）。

---

### Task 1: 按文件处理的批量入口

**Files:**
- Modify: `knife-core/src/main/java/io/dcmknife/core/dicom/BatchRewriter.java`、`FileWriteSupport.java`
- Test: `knife-core/src/test/java/io/dcmknife/core/dicom/BatchRewriterTest.java`、`FileWriteSupportTest.java`

**Interfaces:**
- Produces:
```java
// FileWriteSupport：beforeReplace 在临时文件写完、替换目标之前调用，抛异常则删除临时文件、目标不变
static void writeAtomically(Path target, IOConsumer<OutputStream> writer, IOConsumer<Path> beforeReplace) throws IOException
// BatchRewriter
public interface FileStep {
  Optional<KnifeError> skipReason(Path file, DicomFileInfo info) throws IOException; // 有值则记为跳过
  void write(Path file, OutputStream out) throws IOException;
  void verify(Path file, Path written) throws IOException;                            // 不通过时抛 KnifeException
}
public static BatchSummary runFiles(Target target, FileStep step, EventSink events, StopSignal stop)
```
`run` 与 `runFiles` 共用同一段遍历和计数代码，事件格式不变。`runFiles` 先 `verify`，再备份已有的同名输出，最后替换。

- [ ] **Step 1: 写失败的测试**（`BatchRewriterTest`，`FileStep` 用复制文件内容的假实现）
  - `runFilesKeepsRelativePathAndEmitsFileDone`：输入 `in/p/a.dcm`，断言 `out/p/a.dcm` 存在，`succeeded()==1`，事件有 `file_done` 和 `progress`。
  - `runFilesRecordsSkipReason`：`skipReason` 返回错误码 `NO_PIXEL_DATA`，断言 `skipped()==1`、`failed()==0`、`failures().getFirst().code()` 为 `NO_PIXEL_DATA`，输出不存在。
  - `failedVerifyKeepsExistingOutputWithoutBackup`：输出处先写入 `"old"`，`verify` 抛 `KnifeException(IO_ERROR)`；断言 `failed()==1`，内容仍为 `"old"`，目录中没有 `.bak` 和 `.part`。
  - `successfulRunBacksUpExistingOutput`：断言 `.bak` 内容为 `"old"`，`file_done` 事件含 `backup`。
  - `runFilesStopsBetweenFiles`：第一个文件后触发停止，断言 `total()==1`。
- [ ] **Step 2: 确认失败**：`mvn -B -ntp -pl knife-core test -Dtest=BatchRewriterTest,FileWriteSupportTest`，预期编译失败（方法不存在）。
- [ ] **Step 3: 实现上述接口**。`LinkageError` 也要按单文件失败处理，不能中断整批。
- [ ] **Step 4: 同一命令，预期全部通过**（含原有测试）。
- [ ] **Step 5: 提交** `feat: add a file-level step to BatchRewriter`

### Task 2: TranscodeService 与 JXL 编解码

**Files:**
- Create: `knife-core/src/main/java/io/dcmknife/core/image/LosslessCodec.java`、`JxlCodec.java`、`TranscodeService.java`
- Modify: `knife-core/src/main/java/io/dcmknife/core/result/ErrorCode.java`
- Test: `knife-core/src/test/java/io/dcmknife/core/image/TranscodeServiceTest.java`、`JxlCodecTest.java`

**Interfaces:**
- Consumes: Task 1 的 `BatchRewriter.runFiles`、`FileStep`。
- Produces:
```java
interface LosslessCodec {
  void checkAvailable();                                          // 不可用时抛 CODEC_UNAVAILABLE
  void compress(Path source, OutputStream out) throws IOException;
  boolean samePixels(Path source, Path compressed) throws IOException;
}
public final class TranscodeService {
  public static final String JXL_LOSSLESS = "jxl-lossless";
  public TranscodeService();                                      // 使用 JxlCodec
  TranscodeService(LosslessCodec codec);                          // 测试用
  /** 校验 to、输入输出和编解码库；HTTP 在建任务前调用，run 也会先调用。 */
  public void check(String to, List<Path> inputs, Path outputDir);
  public BatchSummary run(String to, List<Path> inputs, Path outputDir, EventSink events, StopSignal stop);
}
```
`ErrorCode` 末尾追加：

| 名称 | 退出码 | message | hint |
|---|---|---|---|
| `CODEC_UNAVAILABLE` | 2 | 本机没有可用的 JPEG XL 编解码库 | 请从发行包的启动脚本运行，并检查 lib/native/ 下的 OpenCV 库是否完整 |
| `ALREADY_JPEG_XL` | 1 | 文件已是 JPEG XL 格式，已跳过 | 不需要再次压缩 |
| `SOURCE_NOT_LOSSLESS` | 1 | 源文件可能是有损压缩，已跳过 | 请使用未压缩或无损压缩的原始文件 |
| `PIXEL_FORMAT_UNSUPPORTED` | 1 | 不支持无损压缩这种像素格式 | 目前支持 8 或 16 位的灰度图和 RGB 彩色图 |
| `PIXEL_VERIFY_FAILED` | 1 | 压缩后还原的像素与原图不一致，没有写出文件 | 请保留原始文件，并把该文件的像素参数反馈给开发者 |

同时把 `NO_PIXEL_DATA` 的 message 改为“文件没有像素数据”。

- [ ] **Step 1: 写失败的测试** `TranscodeServiceTest`（假编解码：`compress` 复制文件，`samePixels` 返回可设置的值）
  - `skipsWithReason`（参数化）：无 `PixelData` → `NO_PIXEL_DATA`；传输语法 `.110`、`.111`、`.112` → `ALREADY_JPEG_XL`；`.50`、`.81`、`.91` → `SOURCE_NOT_LOSSLESS`。均断言 `skipped()==1`、`failed()==0`。
  - `acceptsLosslessSources`（参数化）：Implicit LE、Explicit LE、Explicit BE、RLE、`.57`、`.70`、`.80`、`.90` 的 `succeeded()==1`。只改文件元信息中的语法即可，假编解码不解码。
  - `rejectsUnsupportedPixels`（参数化）：`PALETTE COLOR`、`YBR_FULL`、`YBR_FULL_422`、`BitsAllocated` 为 1 和 32、有符号 RGB → `failed()==1`，错误码 `PIXEL_FORMAT_UNSUPPORTED`。
  - `uncompressedButOnceLossyIsAccepted`：Explicit LE 且 `LossyImageCompression=01`，`succeeded()==1`。
  - `mismatchFailsWithoutOutput`：`samePixels` 为 false → `PIXEL_VERIFY_FAILED`，输出不存在。
  - `missingCodecFailsBeforeAnyFile`：`checkAvailable` 抛 `CODEC_UNAVAILABLE`，断言 `run` 抛同一错误、没有事件、没有创建输出目录。
  - `rejectsUnknownTarget`：`to="jxl"` → `INVALID_ARGUMENT`，message 含 `jxl-lossless`；`outputDir` 为 null → `INVALID_ARGUMENT`。
- [ ] **Step 2: 写失败的测试** `JxlCodecTest`（无原生库环境）
  - `reportsMissingLibrary`：连续两次 `new JxlCodec().checkAvailable()` 都抛 `CODEC_UNAVAILABLE`。
  - `samePixelsComparesEveryFrame`：未压缩的 2 帧文件与自身比较为 true；改动第 2 帧一个像素后为 false；帧数不同为 false；同一 RGB 图的 `PlanarConfiguration` 0 与 1 两种写法为 true。
  - `fixesOnlyTopLevelColourLabel`：显式 VR 文件，顶层和 `IconImageSequence` 内都写 `XYB`，调用 `static void labelRgb(Path file)` 后顶层为 `RGB`，序列内仍为 `XYB`；顶层为 `MONOCHROME2` 时文件字节不变。
- [ ] **Step 3: 确认失败**：`mvn -B -ntp -pl knife-core test -Dtest=TranscodeServiceTest,JxlCodecTest`，预期编译失败。
- [ ] **Step 4: 实现**
  - 允许的源语法用白名单，另含 Deflated、`.201`、`.202`；不在名单且不是 JPEG XL 的一律 `SOURCE_NOT_LOSSLESS`，detail 为语法名称和 UID。解码器不支持时按单文件失败处理。
  - `compress`：`Transcoder(File)`，`setIncludeFileMetaInformation(true)`，目标 `.110`，先写系统临时文件，`labelRgb` 后再复制到 `out`，最后删除临时文件。不能在 `Transcoder.Handler` 中改颜色标记：dcm4che 在回调之后才写入 `XYB`。
  - `labelRgb`：用 `DicomInputStream.readDataset(Predicate)` 停在顶层 `(0028,0004)`，取 `getTagPosition()`，值为 `XYB ` 时原位改写为 `RGB `（长度相同）。
  - `samePixels`：两个文件各开一个 `DICOM` `ImageReader`，`readRaster(i, null)` 逐帧比较 `getPixels`，按 `BitsAllocated` 取低 8 或 16 位。一次只在内存中保留一帧。
  - `checkAvailable`：在系统临时目录压缩并比对一张 8×8 的 16 位合成图；`LinkageError`、`RuntimeException`、`IOException` 都转成 `CODEC_UNAVAILABLE`。
- [ ] **Step 5: 同一命令加 `ThumbnailServiceTest`，预期全部通过。**
- [ ] **Step 6: 提交** `feat: add lossless JPEG XL transcoding to knife-core`

### Task 3: 命令行、schema 和 MCP

**Files:**
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/TranscodeCommand.java`、`knife-cli/src/main/resources/schemas/transcode.result.schema.json`
- Modify: `KnifeCommand.java`（注册）、`SchemaCatalog.java`（事件别名 `transcode`→`batch`）、`SchemaCommand.java`（说明文字）、`mcp/Guards.java`（`"transcode" → paths, output`）、`mcp/CommandTools.java`（`PROGRESS_COMMANDS`）
- Test: `TranscodeCommandTest.java`（新建）、`AllCommandsContractTest.java`、`CapabilitiesCommandTest.java`、`mcp/GuardsTest.java`

**Interfaces:**
- Consumes: `TranscodeService.run(...)`、`TranscodeService.JXL_LOSSLESS`。
- Produces: `dcmknife transcode <文件或目录>... --to jxl-lossless -o <目录>`；`--to` 和 `-o` 都必填；结果为 `BatchSummary`，经 `BatchResults.toResult("transcode", …)`。schema 与 `edit.result.schema.json` 相同，只改 description。

- [ ] **Step 1: 写失败的测试**
  - `TranscodeCommandTest.missingCodecIsReported`：退出码 2，`/error/code` 为 `CODEC_UNAVAILABLE`，符合 `transcode` schema，输出目录不存在。
  - `TranscodeCommandTest.rejectsUnknownTarget`：`--to jpeg` → 退出码 2、`INVALID_ARGUMENT`。
  - `AllCommandsContractTest` 增加 `transcode no codec`（json，退出码 2）和 `transcode no output`（退出码 2）。
  - `CapabilitiesCommandTest` 的三处命令列表和事件别名断言加入 `transcode`。
  - `GuardsTest.pathOutsideRootsIsRejected` 加两条：`transcode` 的 `paths` 和 `output` 分别在允许目录之外时被拒绝。
- [ ] **Step 2: 确认失败**：`mvn -B -ntp -pl knife-cli -am test -Dtest='TranscodeCommandTest,AllCommandsContractTest,CapabilitiesCommandTest,GuardsTest' -Dsurefire.failIfNoSpecifiedTests=false`
- [ ] **Step 3: 实现**，结构照 `GenCommand`。
- [ ] **Step 4: 同一命令，预期全部通过。**
- [ ] **Step 5: 提交** `feat: add the transcode command`

### Task 4: HTTP 接口、网页和 C-GET

**Files:**
- Modify: `knife-server/.../TaskApi.java`、`UiServer.java`（`CODEC_UNAVAILABLE` → 422）、`knife-ui/src/BatchPage.vue`、`knife-core/.../net/StorageSopClasses.java`
- Test: `TaskApiTest.java`、`UiCommandTest.java`、`RetrieveServiceIT.java`

**Interfaces:**
- Consumes: `TranscodeService.check`、`run`。
- Produces: `POST /api/tasks/transcode`，请求体 `{inputs, outputDir, to}`，成功返回 202 和任务快照，任务类型 `transcode`，标题“JPEG XL 无损压缩 N 个路径”。

- [ ] **Step 1: 写失败的测试**
  - `TaskApiTest.transcodeWithoutCodecCreatesNoTask`：返回 422、`code` 为 `CODEC_UNAVAILABLE`，`GET /api/tasks` 中没有 `transcode` 任务。
  - `TaskApiTest.transcodeRequiresOutputDir`：400、`INVALID_ARGUMENT`。
  - `UiCommandTest` 的页面字符串断言加 `"JPEG XL 无损压缩"`、`"jxl-lossless"`。
  - `RetrieveServiceIT` 的 `TRANSFER_SYNTAXES` 断言末尾加 `UID.JPEGXLLossless`。
- [ ] **Step 2: 确认失败**：`mvn -B -ntp -pl knife-cli -am verify -Dtest='TaskApiTest,UiCommandTest' -Dit.test=RetrieveServiceIT -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false`
- [ ] **Step 3: 实现**
  - 有失败文件时与 `gen` 一样返回 `TaskRegistry.FailedResult`（`PARTIAL_FAILURE`）。
  - `BatchPage.vue`：页签 `{ key: 'transcode', label: 'JPEG XL 无损压缩' }`，排在“字符集修复”之后；不显示“原地修改”；说明文字为“压缩后逐帧核对像素，一致才写出。原文件不变，实例 UID 保留。已是 JPEG XL、可能有损或没有像素的文件会跳过。”；`body()` 返回 `{ inputs, outputDir, to: 'jxl-lossless' }`；页首说明加上“无损压缩为 JPEG XL”。
  - `StorageSopClasses.TRANSFER_SYNTAXES` 末尾加 `UID.JPEGXLLossless`。
- [ ] **Step 4: 同一命令，预期全部通过。**
- [ ] **Step 5: 提交** `feat: offer JPEG XL transcoding in the web UI and C-GET`

### Task 5: 发行包冒烟测试和文档

**Files:**
- Modify: `knife-dist/scripts/phase3-smoke.py`（`--codecs`）、`README.md`、`knife-dist/docs/现场使用说明.md`、`CLAUDE.md`（共用 `batch` 事件的命令列表）

**Interfaces:**
- Consumes: 发行包中的 `transcode` 命令。CI 已在四个平台运行 `--codecs`，不用改工作流。

- [ ] **Step 1: 在 `codecs()` 中增加 JPEG XL 检查**。生成 Explicit LE 的合成文件：12 位无符号灰度、16 位有符号灰度、RGB 交错、RGB `PlanarConfiguration=1` 两帧，以及 `BitsStored=12` 且第 15 位有值的灰度图。
  - 有原生库：前四个成功，最后一个报 `PIXEL_VERIFY_FAILED` 且没有输出；命令退出码 1，`succeeded==4`、`failed==1`。四个输出的传输语法为 `.110`，SOP Instance UID 不变，RGB 文件的颜色标记为 `RGB`，缩略图与原文件的缩略图逐字节相同。
  - 无原生库（`disabled`）：退出码 2，错误码 `CODEC_UNAVAILABLE`，没有输出目录。
- [ ] **Step 2: 打包并运行**：`mvn -B -ntp -Pdist -DskipTests package`，然后 `python knife-dist/scripts/phase3-smoke.py knife-dist/target/dcmknife-0.1.0-SNAPSHOT-win-x64.zip --codecs`，预期退出码 0，含 `"transferSyntax": "1.2.840.10008.1.2.4.110"` 的 PASS 行。
- [ ] **Step 3: 写文档**。README 的功能列表和示例各加一条。《现场使用说明》新增 §2.9.2“无损压缩为 JPEG XL：transcode”，写明命令、跳过规则、支持的像素格式、核对方式和发送测试的后续步骤（`store`）；§2.2.3 加页签；§2.2.2 的预览格式加 JPEG XL。
- [ ] **Step 4: 全量验证**：`mvn -B -ntp verify`，预期 `BUILD SUCCESS`。
- [ ] **Step 5: 提交** `test: cover JPEG XL in the package smoke test and document transcode`
