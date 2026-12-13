# MCP 服务 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `dcmknife mcp`：stdio MCP 服务，把现有命令作为工具提供，默认遮蔽患者身份信息，生产节点发送需人确认，批量操作可取消。

**Architecture:** knife-cli 新增 `io.dcmknife.cli.mcp` 包：自写 JSON-RPC（Jackson）、由 picocli 模型生成工具清单、进程内调用 `Main.run` 执行命令。取消沿用 knife-core 已有的 `StopSignal`，经 `Main.run` → `CommandContext` 传给各服务。生产节点按地址识别在 knife-core 的 `ProductionGuard` 实现，CLI 同样生效。

**Tech Stack:** Java 21、picocli、Jackson、dcm4che 5.36.0、JUnit 5 + AssertJ。不新增依赖。

**Spec:** `docs/superpowers/specs/2026-12-13-mcp-design.md`

## Global Constraints

- 不新增 Maven 依赖；MCP 协议层用现有 Jackson 实现。
- stdout 只有 JSON-RPC 消息（每行一个 JSON）；`mcp` 启动后 `System.out` 重定向到 stderr。
- 工具结果 `structuredContent` = 该命令 `--format json` 的完整外层结构；不得向外层加字段（`envelope.schema.json` 为 `additionalProperties: false`）。遮蔽标记只放在结果 `_meta`：`{"dcmknife/masked": true}`。
- 现有 CLI 退出码、JSON/JSONL schema 不变；唯一的 CLI 行为变化是生产节点按地址识别（Task 1）。
- 遮蔽默认开启，只有启动参数 `--allow-phi` 能关闭；工具参数中没有对应开关。
- 工具参数中不暴露：`--format`、`--home`、`--verbose`、`--no-color`、`--help`、`--version`、`--confirm-production`、`--yes`。
- 文件工具只能访问 `--root` 指定的目录（可重复），默认只有 `<home>/data`。
- 前台工具调用串行执行；后台 scp 事件缓冲上限 200 条；stop 等待上限 30 秒。
- 中文消息、两空格缩进、LF 行尾、提交信息英文并以 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` 结尾。

## Review Focus

- Agent 绕过生产保护：临时地址 `AE@生产IP:端口`、`node_rm`/`node_add --force` 去掉生产标记、大小写或空白不同的主机名。
- stdout 污染：任何命令或库直接写 `System.out`（含 picocli 帮助、logback 控制台 appender、dcm4che 打印）都会破坏协议。
- 取消竞态：取消到达时命令尚未开始、已结束、或正处在关联建立中；取消后下一个调用必须立即可执行。
- 遮蔽遗漏：find 结果中以关键字为键的对象、序列嵌套里的 PN、charset 诊断中的 `rawHex`/解码文本、事件中的值。
- 路径检查绕过：相对路径、`..`、符号链接、Windows 短路径和大小写差异；不存在的输出目录（取其最近存在的上级做真实路径）。

---

### Task 1: 按地址识别生产节点（knife-core + CLI）

**Files:**
- Modify: `knife-core/src/main/java/io/dcmknife/core/config/ProductionGuard.java`
- Modify: 调用 `ProductionGuard.check` 的地方（`grep -rn "ProductionGuard.check"`），使其能拿到节点列表
- Test: `knife-core/src/test/java/io/dcmknife/core/config/ProductionGuardTest.java`（新建或扩充）；`knife-cli` 中 store/move 的现有生产保护测试所在类

**Interfaces:**
- Produces: `ProductionGuard.check(Node target, List<Node> nodes, String confirmProduction)`：若 `target.production()`，或 `nodes` 中存在 `production()` 且 `port` 相同、`host` 去空白后忽略大小写相同的节点 P，则按 P（目标本身是生产节点时按目标）要求 `--confirm-production <P.name()>`；缺失抛 `CONFIRMATION_REQUIRED`，不一致抛 `PRODUCTION_CONFIRMATION_MISMATCH`。message 中写明是因为地址与生产节点 P 相同。

- [ ] **Step 1: 失败测试**：`adHocAddressOfProductionNodeRequiresConfirmation`（临时节点 `PACS@10.0.0.5:104`，列表含生产节点 `prod` 同地址 → `CONFIRMATION_REQUIRED`，message 含 `prod`）；`nonProductionAliasWithProductionAddressRequiresConfirmation`；`hostComparisonIgnoresCaseAndSpaces`；`confirmationNamesTheProductionNode`（给 `prod` 通过，给别名不通过）；`differentPortIsNotProduction`。CLI 层：`store` 到临时地址（与生产节点同地址）无确认参数时退出码 3。
- [ ] **Step 2: 运行确认失败**：`mvn -B -ntp -o -pl knife-core test -Dtest=ProductionGuardTest`，Expected: 编译失败或断言失败。
- [ ] **Step 3: 实现**，调用方传入 `NodeStore.list()`。
- [ ] **Step 4: 运行** knife-core 与 knife-cli 相关测试通过。
- [ ] **Step 5: 现场说明**第 3 节"生产节点的保护机制"加一句：与生产节点地址相同的临时地址或别名同样需要确认。
- [ ] **Step 6: Commit** `fix: treat any destination at a production node's address as production`

### Task 2: 进程内停止信号

**Files:**
- Modify: `knife-cli/src/main/java/io/dcmknife/cli/Main.java`、`KnifeCommand.java`、`CommandContext.java`
- Modify: 传 `StopSignal.NEVER` 的命令（`grep -rn "StopSignal.NEVER" knife-cli/src/main`）和 `ScpCommand`（scp 运行与 `--reindex-only`）
- Test: `knife-cli/src/test/java/io/dcmknife/cli/StopSignalCommandTest.java`

**Interfaces:**
- Produces: `Main.run(String[] args, PrintStream out, PrintStream err, StopSignal stop)`；原三参数版本委托 `StopSignal.NEVER` 之外的新实例（CLI 行为不变）。`CommandContext.stop()` 返回该信号。ScpCommand 的运行在 `stop.onStop(...)` 中调用与关闭钩子相同的停止逻辑；`--reindex-only` 的取消条件同时检查 `stop.stopped()`。

- [ ] **Step 1: 失败测试**：在线程中 `Main.run(["store", <500 个合成文件目录>, <测试 SCP>, "--format","json"], ..., stop)`，收到第一个 file 事件后 `stop.stop()` → 返回结果中已发送数 < 500 且结果表示被中断（沿用 store 现有的中断表示）；随后 `--resume` 完成剩余文件。`scp store` 在线程中运行，`stop.stop()` 后 5 秒内返回汇总（`exitReason` 为现有的中断值）。`gen` 大批量被停止后生成数 < 请求数。
- [ ] **Step 2: 运行确认失败。**
- [ ] **Step 3: 实现**：各命令把 `StopSignal.NEVER` 换成 `context.stop()`；不支持停止的命令不变。
- [ ] **Step 4: 全部 knife-cli 测试通过**（`mvn -B -ntp -o -pl knife-cli -am verify`）。
- [ ] **Step 5: Commit** `feat: let in-process callers stop long-running commands`

### Task 3: JSON-RPC 与协议骨架

**Files:**
- Create: `knife-cli/src/main/java/io/dcmknife/cli/mcp/McpServer.java`、`JsonRpc.java`
- Test: `knife-cli/src/test/java/io/dcmknife/cli/mcp/McpServerTest.java`

**Interfaces:**
- Produces: `McpServer(InputStream in, PrintStream out, McpTools tools, McpOptions options)`，`int serve()`（stdin 结束时返回 0）。处理：`initialize`（协商版本：客户端请求的版本在 `SUPPORTED_VERSIONS` 中则回同一版本，否则回最新版本；`capabilities.tools`；`serverInfo` 用 dcmknife 版本；记录客户端是否声明 `elicitation`）、`notifications/initialized`、`ping`、`tools/list`、`tools/call`、`notifications/cancelled`。未知方法回 `-32601`，解析错误 `-32700`，参数错误 `-32602`。服务端发起的请求（elicitation）带自增 id，响应按 id 匹配。
- 线程：读线程只做解析与分发；`tools/call` 进入单线程执行器（串行）；cancel 按请求 id 找到正在执行的调用并 `stop.stop()`，排队中的直接移除并不回响应（按规范）。

- [ ] **Step 1: 失败测试**：`initializeNegotiatesVersion`、`unknownMethodReturnsMethodNotFound`、`malformedLineReturnsParseError`、`pingReturnsEmptyResult`、`callsAreSerialized`（两个慢的假工具，第二个在第一个结束后才开始）、`cancelStopsRunningCall`、`eofReturnsZero`。用假的 `McpTools` 实现。
- [ ] **Step 2-4:** 失败 → 实现 → 通过。
- [ ] **Step 5: Commit** `feat: add a minimal MCP JSON-RPC server over stdio`

### Task 4: 工具清单与执行

**Files:**
- Create: `knife-cli/src/main/java/io/dcmknife/cli/mcp/McpTools.java`（接口）、`CommandTools.java`
- Test: `knife-cli/src/test/java/io/dcmknife/cli/mcp/CommandToolsTest.java`

**Interfaces:**
- Produces: `List<ObjectNode> list()`；`ToolResult call(String name, JsonNode arguments, CallContext ctx)`，`ToolResult(ObjectNode structured, boolean isError, ObjectNode meta)`；`CallContext` 含 `StopSignal stop`、进度回调、elicitation 回调。
- 清单由 `new CommandLine(new KnifeCommand(...))` 的模型生成：叶子命令，名字为命令路径用 `_` 连接；排除 `ui`、`mcp`、scp 的三个服务（由 Task 7 提供）；选项名去掉前导 `-` 并把 `-` 换成 `_` 作为属性名，arity 0 → boolean，可重复 → string 数组，其他 → string，有 completionCandidates/枚举时给 `enum`；位置参数按 paramLabel 命名，必填进 `required`；description 用命令的中文描述。
- `outputSchema`：`envelope.schema.json` 内容中把 `result` 替换为该命令 result schema（`SchemaCatalog` 加载），无 result schema 的命令只给外层结构。
- 执行：参数还原为 argv（布尔为真只加开关；数组逐项重复选项），追加 `--format json --home <home>`，`Main.run(argv, out, err, ctx.stop())`；解析 out 中的 JSON 作为 structured；`ok:false` → `isError:true`。content 中放一条 text，内容为紧凑 JSON。

- [ ] **Step 1: 失败测试**：`everyLeafCommandBecomesATool`（与 capabilities 的叶子命令一致，排除项除外）、`hiddenOptionsAreNotExposed`、`repeatableOptionIsArray`、`requiredPositionalIsRequired`、`outputSchemaWrapsResultSchema`、`echoCallReturnsEnvelope`（对 TestScp）、`failedCommandSetsIsError`、`unknownArgumentIsInvalidArgument`。
- [ ] **Step 2-4:** 失败 → 实现 → 通过。
- [ ] **Step 5: Commit** `feat: expose dcmknife commands as MCP tools`

### Task 5: 守卫——路径范围、节点限制、生产确认

**Files:**
- Create: `knife-cli/src/main/java/io/dcmknife/cli/mcp/Guards.java`
- Test: `knife-cli/src/test/java/io/dcmknife/cli/mcp/GuardsTest.java`

**Interfaces:**
- 路径参数清单：在 `Guards` 中维护"工具 → 是路径的参数名"映射（dump、charset、edit、anon、gen、store 的输入与 `-o`/输出目录、get 的输出目录、scp 的 `--dir` 及 MWL 数据文件等，逐个核对命令类）。检查：解析为绝对路径并规范化；存在时取 `toRealPath()`，不存在时取最近存在上级的 realPath 拼回余下部分；必须在某个 root 的 realPath 之下，否则 `INVALID_ARGUMENT`（message 说明允许的根），不执行命令。
- 节点限制：`node_rm`/`node_add`（含 `--force`）/其他修改节点的子命令，若目标名是已有生产节点、或新增名与生产节点同名，返回 `INVALID_ARGUMENT`，message"生产节点只能由人在命令行中修改"。新增带 production 的节点允许。
- 生产确认：命令结果 error.code 为 `CONFIRMATION_REQUIRED` 时，若客户端支持 elicitation，发 `elicitation/create`，message 写明操作、节点名、地址；requestedSchema 为单个布尔 `confirm`；`action=="accept" && confirm==true` 则追加 `--confirm-production <节点名>` 重跑一次（节点名从原错误 message/结果中取，必要时在 Task 1 的异常中把节点名放进 error 的稳定位置）；否则返回原结果。不支持 elicitation 时在原 error.message 后补一句需要由人在命令行执行。

- [ ] **Step 1: 失败测试**：`pathOutsideRootsIsRejected`、`dotDotEscapeIsRejected`、`missingOutputDirUnderRootIsAllowed`、`defaultRootIsHomeData`、`cannotRemoveProductionNode`、`cannotForceOverwriteProductionNode`、`canAddProductionNode`、`productionStoreAcceptedViaElicitation`、`productionStoreDeclinedKeepsError`、`noElicitationSupportKeepsErrorWithHint`。
- [ ] **Step 2-4:** 失败 → 实现 → 通过。
- [ ] **Step 5: Commit** `feat: guard MCP tools with path roots, node limits and production confirmation`

### Task 6: 患者信息遮蔽

**Files:**
- Create: `knife-cli/src/main/java/io/dcmknife/cli/mcp/PhiMasker.java`
- Test: `knife-cli/src/test/java/io/dcmknife/cli/mcp/PhiMaskerTest.java`

**Interfaces:**
- `boolean mask(ObjectNode envelope)`（返回是否改动）。规则：遍历所有对象；dataset 元素（有 `vr`/`keyword`/`values` 或 dump schema 中的等价字段，按 `dump.result.schema.json` 核对实际字段名）若 VR 为 PN 或关键字在清单中 → values 替换为 `"***"`（保留数组长度），递归序列；以清单关键字或 PN 关键字为键的对象字段 → 值替换为 `"***"`；charset 诊断项（按 `charset.result.schema.json` 字段名）对被遮蔽字段删除 `rawHex` 与各候选解码文本，保留 `verdict`、`validIn`、建议字符集与字节长度。
- 清单：PatientID、OtherPatientIDs、OtherPatientIDsSequence、IssuerOfPatientID、PatientBirthDate、PatientBirthTime、PatientAddress、PatientTelephoneNumbers、PatientMotherBirthName、MilitaryRank、MedicalRecordLocator、EthnicGroup、PatientComments；以及全部 PN。
- 在 CommandTools 中，未开启 `--allow-phi` 时对每个结果调用，改动则在 `_meta` 加 `dcmknife/masked: true`。

- [ ] **Step 1: 失败测试**：用真实命令输出（对 `TestDicom` 合成的含中文姓名文件跑 dump、`dump --charset-check`、charset、对 TestMwlScp 或 TestScp 的 find）断言：PatientName/PatientID/出生日期为 `***`；StudyInstanceUID、StudyDate 保留；序列内 PN 被遮蔽；charset 结果中无 `rawHex` 和解码文本但有 `validIn`；`--allow-phi` 时原样；结果仍通过对应 result schema 校验。
- [ ] **Step 2-4:** 失败 → 实现 → 通过。
- [ ] **Step 5: Commit** `feat: mask patient identity in MCP tool results by default`

### Task 7: 后台模拟服务工具

**Files:**
- Create: `knife-cli/src/main/java/io/dcmknife/cli/mcp/BackgroundServices.java`
- Test: `knife-cli/src/test/java/io/dcmknife/cli/mcp/BackgroundServicesTest.java`

**Interfaces:**
- 工具 `scp_store_start|status|stop`、`scp_mwl_*`、`scp_qr_*`。start 参数 schema 取对应 scp 子命令（同 Task 4 规则，经 Task 5 路径检查）；在后台线程 `Main.run([...,"--format","jsonl"], pipe, err, stop)`，逐行解析为事件进入环形缓冲（200 条，记录是否截断），最后一行为结果。重复 start 返回 `INVALID_ARGUMENT`"已在运行"。status 返回 `{running, port, events, truncated, result}`（port 取自 `scp_started` 事件）。stop 调用 `stop.stop()` 并等待结果最多 30 秒。遮蔽同样作用于事件与结果。`closeAll()` 在服务退出时调用。

- [ ] **Step 1: 失败测试**：start store → 用 TestSender 发 2 个文件 → status 有 2 个 file 事件且 PatientName 被遮蔽 → stop 返回汇总 filesStored=2；重复 start 报错；事件超过 200 条时 truncated=true；closeAll 停止全部。
- [ ] **Step 2-4:** 失败 → 实现 → 通过。
- [ ] **Step 5: Commit** `feat: run the simulated SCPs as MCP background services`

### Task 8: `dcmknife mcp` 命令、进度、契约

**Files:**
- Create: `knife-cli/src/main/java/io/dcmknife/cli/commands/McpCommand.java`
- Modify: `KnifeCommand.java`（注册）、`CapabilitiesCommandTest`、`AllCommandsContractTest`（mcp 不输出 JSON 结果：按现有对 `ui` 的处理方式排除或特殊化）
- Test: `knife-cli/src/test/java/io/dcmknife/cli/McpIT.java`

**Interfaces:**
- `dcmknife mcp [--home] [--root <目录>]... [--allow-phi]`：启动时 `System.setOut(stderr)`，持有原 stdout 给 McpServer；stdin 结束 → `BackgroundServices.closeAll()` → 退出 0。`initialize` 结果的 `instructions` 用中文简述：遮蔽是否开启及其局限（路径、私有 tag、自由文本不遮蔽）、生产确认方式、允许的根目录。
- 进度：tools/call 带 `_meta.progressToken` 时，把命令 jsonl 的进度/文件事件转为 `notifications/progress`（为此该调用以 `--format jsonl` 执行，最后一行作为结果；只对有 events schema 的命令这样做）。

- [ ] **Step 1: 失败测试（McpIT，子进程运行 `io.dcmknife.cli.Main mcp`，classpath 同测试）**：initialize → tools/list 含 echo/find/store/scp_store_start → tools/call echo 对 TestScp 成功 → dump 合成文件 PatientName 为 `***` 且 `_meta` 有遮蔽标记 → `--allow-phi` 子进程不遮蔽 → 带 progressToken 的 store 收到 progress 通知 → 取消一个 500 文件的 store 后下一个 ping 立即返回 → stdout 每一行都是合法 JSON-RPC。
- [ ] **Step 2-4:** 失败 → 实现 → 通过；全量 `mvn -B -ntp -o verify` 通过。
- [ ] **Step 5: Commit** `feat: add the dcmknife mcp command`

### Task 9: 冒烟与文档

**Files:**
- Modify: `knife-dist/scripts/phase3-smoke.py`（新增 `mcp` 阶段：以发行包启动 `mcp --root <tmp>`，initialize、tools/list、tools/call version 与 dump，断言遮蔽，关闭 stdin 后进程 10 秒内退出）
- Modify: `knife-dist/docs/现场使用说明.md`（新增"在 Claude 中使用（MCP）"一节：Claude Code `claude mcp add dcmknife -- <路径>/dcmknife mcp --root <目录>` 与 Claude Desktop 配置 JSON 示例，Windows 用 `dcmknife.cmd`；`--root`、`--allow-phi`、生产确认、遮蔽局限）
- Modify: `README.md` 功能列表加一行 MCP。

- [ ] **Step 1:** 改脚本；本地对 win-x64 zip（先 `mvn -Pdist -DskipTests package`）运行 `python knife-dist/scripts/phase3-smoke.py <zip>` 通过。
- [ ] **Step 2:** 文档。
- [ ] **Step 3: Commit** `docs: document dcmknife mcp and add it to the package smoke test`
