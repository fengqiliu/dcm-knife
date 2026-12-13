# MCP 服务设计（`dcmknife mcp`）

2026-12-13

## 目的

让支持 MCP 的 Agent（Claude Code、Claude Desktop 等）直接把 dcmknife 的功能当作工具调用，不必拼命令行、解析输出。设计文档 §5.12 已把它列为第一项后续工作，并约定沿用 `dcmknife/v1` 的 JSON 结构，不另行设计输出格式。

假定的使用者：到现场的实施工程师，在自己的电脑上用 Claude Code 或 Claude Desktop 连接 dcmknife，排查与医院 RIS/PACS 的对接问题。现场数据是真实患者数据，网络里有生产 PACS，因此保护措施按严格的默认值设计。

## 目标

- `dcmknife mcp`：stdio 方式的 MCP 服务，随五个平台的 zip 发布，无需额外安装。
- 每个现有命令一个工具，结果就是该命令 `--format json` 的外层结构（`schema`、`command`、`ok`、`result`、`diagnosis`、`error`）。
- 模拟服务端（scp store/mwl/qr）作为后台任务运行，Agent 可以启动、查看状态、停止。
- 默认不向模型泄露患者身份信息；向生产节点发送必须由人确认；文件工具只能访问启动时允许的目录。

## 非目标

- HTTP/SSE 传输、MCP resources 和 prompts。
- `ui` 命令不作为工具提供。
- 不新增业务功能：工具只是现有命令的另一种入口。

## 反目标

- Agent 能自己确认向生产节点发送（例如自行填入 `--confirm-production`）。
- 默认配置下，患者姓名、ID 等出现在返回给模型的结果里。
- 任何日志或命令输出混进 stdout，破坏 JSON-RPC 流。
- 工具的结果结构与命令行 `--format json` 不一致，导致 Agent 两边要学两套。

## 方案

1. **自己实现 JSON-RPC 层（选定）**：在 knife-cli 中用现有的 Jackson 实现 MCP 所需的最小协议面（initialize、tools/list、tools/call、elicitation、通知），不增加依赖，zip 体积不变。代价是协议版本更新需要自己跟进。
2. 官方 Java MCP SDK：协议细节由 SDK 维护，但会带入 Reactor 等依赖，zip 变大、需要下载新依赖。
3. 外部包装（例如用其他语言写一个调用 CLI 的 MCP 服务）：要求现场另装运行环境，违反"解压即用"。

## 设计

### 进程与输出

- `dcmknife mcp [--home <目录>] [--root <目录>]... [--allow-phi]`。
- 启动后立即把 `System.out` 换成 stderr，只有 JSON-RPC 写手持有原始 stdout；日志照旧走 stderr。消息按 MCP stdio 约定逐行一个 JSON。
- 协议版本：实现时取当时最新的 MCP 规范版本，并接受客户端请求的、我们支持的较早版本；不支持的版本按规范返回我们支持的版本。

### 工具

- 工具清单由 picocli 命令模型生成（与 `capabilities` 同源）：每个叶子命令一个工具，名字为命令路径用下划线连接，例如 `echo`、`find`、`node_list`、`node_add`、`scp_store_start`。
- `inputSchema`：每个选项和位置参数一个属性，类型由元数据决定（开关为 boolean，可重复选项为字符串数组，其他为字符串；有取值范围的给 enum），必填项进入 `required`。`--format`、`--home`、`--verbose`、`--no-color`、`--help`、`--version`、`--confirm-production`、`--yes` 不暴露。
- `outputSchema`：外层结构（`envelope.schema.json`）与该命令 result schema 的组合，与 `structuredContent`（完整外层结构）一致。
- 调用：把参数还原成命令行参数，追加 `--format json`、`--home`，在进程内调用 `Main.run(args, out, err)`，`out` 捕获的 JSON 作为 `structuredContent`，同时以文本形式放进 `content`。命令失败（`ok: false`）时设置 `isError: true`，结构不变。stderr 中的内容不返回给模型。
- 同一时间只执行一个前台工具调用（逐个处理），避免共享的节点配置和输出流交错。
- **取消与进度**：收到 `notifications/cancelled` 时真正停止正在执行的命令。store、anon、edit、get、move、gen 和 `scp qr --reindex-only` 等批量操作接入一个进程内的外部停止信号（与现有 Ctrl+C 关闭钩子走同一条停止路径），停在当前文件或子操作之后；store 停止后可用 `--resume` 续传。请求带 `progressToken` 时，把命令的 jsonl 进度事件转成 `notifications/progress`。后台服务的 stop 工具使用同一停止入口，不依赖关闭钩子。
- 提供的工具：version、capabilities、schema、node 的各子命令、dump、charset、edit、anon、gen、echo、find、store、move、get。

### 后台服务

- scp store、scp mwl、scp qr 各提供三个工具：`scp_<类型>_start`（参数同对应命令）、`scp_<类型>_status`、`scp_<类型>_stop`。
- start 在后台线程中以 `--format jsonl` 运行对应命令，事件写入内存缓冲；每种类型同一时间只允许一个实例，重复启动返回错误。
- status 返回 `running`、监听端口、到目前为止的事件（最多最近 200 条，超出时说明已截断）和结束后的汇总结果。
- stop 请求停止并等待汇总结果（最长 30 秒）。MCP 连接断开（stdin 结束）时停止全部后台服务后退出。

### 患者信息遮蔽

- 默认对返回给模型的结果做遮蔽，`--allow-phi` 关闭遮蔽。该开关只能在启动时由人设置，没有对应的工具参数。
- 遮蔽对象：VR 为 PN 的所有元素，以及 PatientID、OtherPatientIDs、OtherPatientIDsSequence 内容、IssuerOfPatientID、PatientBirthDate、PatientBirthTime、PatientAddress、PatientTelephoneNumbers、PatientMotherBirthName、MilitaryRank、MedicalRecordLocator、EthnicGroup、PatientComments。UID、检查日期等对接排查需要的值保留。
- 实现：在结构化结果上递归处理，对 dataset 元素（含 `keyword`/`vr`/`values`）和以这些关键字命名的字段（包括 find 结果中以关键字为键的对象），把值替换为 `"***"`。外层结构不加字段（envelope schema 不允许额外属性，CLI 契约不变）；是否遮蔽通过工具结果的 `_meta`（`{"dcmknife/masked": true}`）告知。
- 字符集诊断（`charset` 工具、`dump --charset-check`）在遮蔽模式下，对被遮蔽字段去掉 `rawHex` 和各候选字符集解出的文本，保留诊断结论：声明的字符集、每个候选字符集能否无错解码（`validIn`）、建议的字符集、`verdict` 和字节长度。这通常足以判断该用哪个字符集；需要看到具体文字时，由人以 `--allow-phi` 重新启动服务。
- 遮蔽只作用于 MCP 返回；工具的副作用（写文件、发送）使用真实数据。
- 已知局限：文件路径、私有 tag、自由文本中的身份信息不在遮蔽范围内，在 `instructions` 和现场说明中写明。

### 生产节点确认

- **按地址识别生产节点（knife-core，CLI 同样生效）**：store、move、get 的目标若是临时地址 `AE@主机:端口`，或是未标记生产的节点，只要主机和端口与任一生产节点相同，就按该生产节点处理，需要 `--confirm-production <该生产节点名>`。主机比较去空白、忽略大小写，不解析域名（与 QR 模拟服务的 C-MOVE 目标检查一致）。这是 CLI 行为变化，写入现场说明。
- **MCP 下节点配置受限**：`node_rm` 不能删除生产节点；`node_add` 不能覆盖已有的生产节点（`--force` 对生产节点无效），也不能新增与生产节点同名的节点；其他修改节点的子命令同理。被拒绝时返回 `INVALID_ARGUMENT` 并说明需要由人在命令行操作。新增带 `--production` 的节点是允许的（只会让保护更严格）。
- 工具参数里没有 `--confirm-production`。命令返回 `CONFIRMATION_REQUIRED`（退出码 3）时：
  - 客户端声明支持 elicitation：向人发出确认请求，服务端先写明操作、目标节点名和地址（来自配置），其后在“以下为 Agent 提供的参数，仅供核对：”一节中每行列出一个 Agent 提供的参数（换行等字符转义，不能伪造新的段落）；人接受后以 `--confirm-production <节点名>` 重新执行一次；拒绝或取消则返回原错误。
  - 客户端不支持 elicitation：直接返回原错误，并在 message 中说明需要在命令行由人执行。
- QR 模拟服务的 C-MOVE 目标本来就拒绝生产节点，不变。

### 文件访问范围

- `--root` 可重复；home 下的 `data/` 总是允许（get、scp store 等默认输出到其下，给了 `--root` 也要能继续处理这些文件），未给出 `--root` 时只允许它。
- 带文件或目录参数的工具（dump、charset、edit、anon、gen、store、get 的输出目录、scp 的存储目录等）调用前检查参数解析后的真实路径都在允许的根之下，否则返回 `INVALID_ARGUMENT`，不执行命令。检查对象由命令元数据中标为路径的参数决定。

### 测试

- 单元：JSON-RPC 编解码、initialize 版本协商、tools/list 生成（每个工具的 inputSchema 与命令元数据一致）、参数还原、遮蔽规则、路径检查。
- 集成：以子进程或进程内管道驱动 `dcmknife mcp`，完成 initialize → tools/list → tools/call（echo 一个测试 SCP、dump 合成文件并确认 PatientName 被遮蔽、`--allow-phi` 下不遮蔽）；scp store 后台启动、发送、status、stop；向生产节点 store：支持 elicitation 时接受和拒绝两种路径、不支持时返回错误；stdout 中只有合法的 JSON-RPC 行。
- 冒烟：phase 冒烟脚本增加一段，用发行包执行 initialize 和一次 tools/call。

### 文档

- 现场使用说明新增一节：在 Claude Code / Claude Desktop 中配置 `dcmknife mcp`（含各平台命令路径示例）、`--root` 和 `--allow-phi` 的含义、生产确认的行为和遮蔽的局限。
- capabilities 输出中加入 `mcp` 命令。

## 由我决定的部分

- 工具命名和参数映射规则、遮蔽字段清单、事件缓冲上限 200 条、stop 等待 30 秒。
- 前台调用串行执行。
- 遮蔽标记放在 `_meta`，不改 envelope schema；`outputSchema` 用外层结构与 result 的组合。
- 前台调用可取消，批量操作接入外部停止信号，带 progressToken 时发送进度通知。

## 评审后已确认（用户）

- 按地址识别生产节点（含 CLI 行为变化），MCP 下禁止删除、覆盖或修改生产节点。
- 遮蔽模式下字符集诊断只保留结论，不返回原始字节和解码文本。

## 留给实现

- 选项的类型和"是否路径"从 picocli 元数据推断的具体方式（可在命令类上补充注解或在 MCP 层维护一张映射表）。
- elicitation 请求的具体字段格式按实现时的规范版本。
