# Storage Commitment 与 MPPS 模拟端设计

日期：2026-12-13
状态：待用户审阅

## 1. 目的与背景

原设计（`2026-12-11-dcm-knife-design.md` §2）把 Storage Commitment 和 MPPS 列为第二版首选。现场对接中，这两项常见的问题是"设备说影像归档了，PACS 那边其实没有""检查做完了，状态没回到 RIS"。

两个方向都要做：

- **模拟端（本设计）**：dcmknife 模拟 PACS 回复存储承诺，模拟 RIS 接收 MPPS。设备、RIS 可以单独测通，并看清它们发了什么、错在哪。
- **客户端（下一步，另写设计）**：dcmknife 当设备，去测真实 PACS 的存储承诺和真实 RIS 的 MPPS。

用户已确认的范围：正常应答加诊断，外加两种故障模拟（部分影像确认失败、回报方式可选）。MPPS 完成后自动更新 Worklist 的联动不做。

## 2. 目标、非目标、反目标

### 目标

1. `scp store` 支持 Storage Commitment Push Model（SCP 角色）：按自己收到的影像如实回复承诺结果。
2. `scp mwl` 支持 MPPS（SCP 角色）：接收 N-CREATE、N-SET，保存每条 MPPS，按标准检查内容和状态变化，并与 Worklist 对照，给出中文诊断。
3. 存储承诺的故障模拟：指定部分影像确认失败；回报走原关联还是新开关联可选。
4. 命令行、Web 界面、MCP 三处都能用；事件和结果遵守现有 JSON 契约。

### 非目标

- 客户端方向（`commit`、`mpps` 命令）：下一步单独设计。
- MPPS 完成后自动更新或隐藏 Worklist 条目。
- MPPS 的故障模拟（拒绝、延迟等）。
- Storage Commitment Pull Model（已废止）、Instance Availability Notification、GPPPS。
- 把 MPPS 转发给其他系统。

### 反目标

- **承诺了不存在的影像**：只有收图目录里确实有、文件仍在、SOP 类一致的影像才能回成功。
- **设备因模拟承诺删除本地影像而丢图**：不少设备收到成功承诺后会自动删除本地影像。模拟端启用存储承诺时，在启动事件和 stderr 中用中文提示这一风险；现场使用说明写明。
- **诊断看不懂**：回报失败、MPPS 不合规都要给中文原因和建议，不能只给状态码。

## 3. 约束

- 只用 dcm4che 5.36.0 已有的 N-ACTION、N-EVENT-REPORT、N-CREATE、N-SET 支持，不加新依赖。
- 规模：一次承诺请求按最多 100,000 个实例设计，逐个查询不能是全表扫描。
- 便携：新增的数据都写在便携目录 `data/` 下。
- 保持现有 CLI 退出码、JSON schema（只做新增）、stdout 与 stderr 的分工。

## 4. 做法

考虑过三种：

| 做法 | 说明 | 结论 |
|---|---|---|
| A. 并入现有服务 | 存储承诺并入 `scp store`，MPPS 并入 `scp mwl`，同一个 AE 提供多种服务 | **采用**。真实 PACS、RIS 大多这样配置；承诺直接复用收图记录，MPPS 直接对照 Worklist |
| B. 新开独立服务 | `scp commit`、`scp mpps` | 不采用：要另配 AE 和端口，与现场配置不符，承诺还得另找收图记录 |
| C. 自己实现 DIMSE 消息层 | 不用 dcm4che 的服务基类 | 不采用：dcm4che 已支持，自己实现只会增加出错面 |

## 5. 设计

### 5.1 存储承诺（`scp store`）

**能力**：默认启用 Storage Commitment Push Model SOP Class（`1.2.840.10008.1.20.1`）的 SCP 角色。`--no-commit` 关闭，用于模拟不支持存储承诺的 PACS（表示上下文会被拒绝）。

**判定"已收妥"**：对 N-ACTION 请求中 Referenced SOP Sequence 的每一项：

- 能找到同一 SOP Instance UID 的影像、对应文件仍存在、SOP Class UID 一致：成功。
- 找不到，或文件已不在：失败，原因 `0x0112`（No such object instance）。
- SOP 类不一致：失败，原因 `0x0119`（Class/Instance conflict）。

查找来源：

- 默认写 QR 索引（`data/index.db`）时，按 `sop_iuid` 查索引（已有索引 `instance_sop`），只认收图目录（`--dir`）下的记录。这样 scp 重启后，之前收到的影像也能承诺。
- `--no-index` 时，只认本次运行期间收到的影像（内存集合）。

不区分影像的来源（用户已确认）：经 C-STORE 收到的、手工复制进收图目录后被索引的、以前其他设备发来的，只要在收图目录里，一律算收妥。这与真实 PACS 一致，也不需要改索引结构。代价是现场手工往收图目录拷文件后，测不出"设备其实没发成功"。

**回报方式**：`--commit-reply auto|same|new`，默认 `auto`。

- `same`：在发来请求的原关联上发 N-EVENT-REPORT；原关联已断开时记为失败并给诊断。
- `new`：新开关联发送。
- `auto`：结果就绪时原关联仍在就用原关联，否则新开关联。

新开关联的目标按顺序确定：

1. `--commit-reply-to <节点名|AE@主机:端口>` 显式指定；
2. 节点表中 AE Title 等于请求方 Calling AE 的节点；
3. 请求方连接的 IP，加上 `--commit-reply-port <端口>`。

三者都没有时，回报失败，诊断提示配置其中一项。

**故障模拟**：

- `--commit-fail-uid <UID>`，可重复：这些实例一律回失败。
- `--commit-fail-every <N>`：每个请求中，第 N、2N、3N… 个实例回失败。结果确定，方便重复测试。
- `--commit-fail-reason <状态码>`：故障模拟的失败原因，默认 `0x0110`（Processing failure）。
- `--commit-delay <秒>`：结果就绪前等待的秒数，默认 0。配合 `auto` 可以测"设备先断开、PACS 再另开关联回报"。（我的决定：代价很小，而且是测试回报方式所必需的。）

**处理流程**：N-ACTION 立即回成功响应（表示请求已接受），然后在后台计算结果，按回报方式发 N-EVENT-REPORT。全部成功用 Event Type ID 1，有失败用 2。

**事件**（加入 `scp.events.schema.json`）：

- `commit_request`：`callingAet`、`transactionUid`、`count`。
- `commit_report`：`transactionUid`、`succeeded`、`failed`、`failures`（`{sopInstanceUid, sopClassUid, reason, reasonText}`，最多 1000 条，超出时 `failuresTruncated: true`）、`mode`（same/new）、`destination`、`ok`，失败时附中文诊断 `diagnosis`。

回报所用的关联同样产生 `association` 诊断报告。`scp` 结果的汇总里增加 `commitRequests`、`commitReportsFailed`。

**与退出条件和停止的关系**（我的决定）：

- 回报所用的出站关联产生 `association` 诊断报告，但不计入 `associations`、`--max-associations`，也不刷新空闲计时；`commit_request`、`commit_report`、`mpps_received` 事件刷新空闲计时。
- 退出条件满足或收到停止信号后，先停止接受新关联，再等待已接受的承诺请求全部回报完：最长等到 `--commit-delay` 加 15 秒，之后才停线程池。超时没发出的回报记一条 `commit_report`，`ok: false`，诊断为"服务停止前未能发出回报"。
- MCP 的 `scp_*_stop` 等待上限（现为 30 秒）在启用 `--commit-delay` 时相应延长为 `--commit-delay` 加 30 秒。

**启动提示**：启用存储承诺时，`scp_started` 事件带 `commit: true`，stderr 输出中文提示："设备收到成功的存储承诺后可能删除本地影像，测试时请确认设备的自动删除设置。"

### 5.2 MPPS（`scp mwl`）

**能力**：默认启用 Modality Performed Procedure Step SOP Class（`1.2.840.10008.3.1.2.3.3`）的 SCP 角色。`--no-mpps` 关闭。

**保存**：每条 MPPS 在内存中按 SOP Instance UID 保存当前合并后的内容。每次 N-CREATE、N-SET 后写入 `--mpps-dir`（默认 `data/mpps/`）下的 `<SOP Instance UID>.dcm`（取安全文件名）。scp 启动时读入目录里已有的 MPPS，所以重启后 N-SET 仍能找到之前的 N-CREATE。

**按标准应答**（这些是标准规定的行为，不是故障模拟）：

| 情况 | 应答 |
|---|---|
| N-CREATE 的 SOP Instance UID 已存在 | `0x0111` Duplicate SOP instance |
| N-CREATE 的状态不是 IN PROGRESS | `0x0106` Invalid attribute value |
| N-SET 的实例不存在 | `0x0112` No such object instance |
| N-SET 时 MPPS 已是 COMPLETED 或 DISCONTINUED | `0x0110` Processing failure，Error ID `0xA310`（不能再修改） |
| N-SET 把状态改回 IN PROGRESS 以外的非法值 | `0x0106` |

其余内容问题不拒绝，照常接收，只在诊断中列出（下面的检查项）。

**内容检查**（每条结果：级别 error 或 warn、代码、中文说明）：

- N-CREATE 缺 PS3.4 F.7.2 规定的 1 类属性：Performed Procedure Step ID、Performed Station AE Title、开始日期和时间、Modality、Scheduled Step Attributes Sequence（含 Study Instance UID）。
- 变为 COMPLETED 或 DISCONTINUED 时缺结束日期和时间。
- COMPLETED 但 Performed Series Sequence 为空（warn）。
- 字符集：Specific Character Set 与内容不符时，复用现有字符集诊断。

**与 Worklist 对照**：取 Scheduled Step Attributes Sequence 的每一项，在当前 Worklist 中查找，依次按 Accession Number、Scheduled Procedure Step ID、Study Instance UID 匹配：

- 找到时，核对患者 ID、患者姓名、Study Instance UID 是否一致，不一致逐项报 error。
- 找不到时报 warn（"未排程检查"，IHE 允许，但常是 Accession Number 传错的信号）。

**事件**：`mpps_received`，字段为 `op`（create/set）、`sopInstanceUid`、`status`、`callingAet`、`responseStatus`、`worklistMatch`（`{matched, by, accessionNumber, patientId, patientName}`）、`findings`。患者字段经 MCP 遮蔽（键名在现有遮蔽清单内，需确认 `patientName` 也被覆盖）。`scp` 结果汇总增加 `mppsCreated`、`mppsSet`、`mppsRejected`。

### 5.3 Web 界面

`ScpPage`：

- Storage SCP 面板增加存储承诺开关、回报方式、回报目标、失败模拟选项，以及"承诺记录"列表：每个请求一行，可展开看失败的实例。
- MWL SCP 面板增加 MPPS 开关，以及"MPPS 记录"列表：每条一行，显示状态、对照结果、问题数，可展开看诊断。

`knife-server` 的 `ScpApi` 透传新选项和新事件。

### 5.4 MCP

工具参数从 picocli 模型自动生成，新选项自然出现在 `scp_store_start`、`scp_mwl_start` 中。`--commit-reply-to` 指向生产节点时不需要生产确认：它只发承诺结果，不发影像。新事件经现有遮蔽处理。

### 5.5 测试

- **单元测试**：
  - 承诺判定：找到、找不到、文件已删、SOP 类不一致、按 UID 和按 every 的故障模拟；
  - MPPS 状态机与内容检查；
  - Worklist 对照。
- **集成测试（loopback）**：用 dcm4che 搭一个测试用的 SCU，测试代码放在 test 目录下：
  - 存储承诺分三种场景：原关联回报；设备断开后新开关联回报（测试 SCU 同时监听）；回报目标不可达时的诊断；
  - MPPS：N-CREATE 后 N-SET 完成；重复 N-CREATE；改已完成的 MPPS；重启后 N-SET。
- **规模**：`-Pscale` 中加一个 100,000 实例承诺请求的用例。
- **互通**：DCMTK 没有存储承诺和 MPPS 的客户端工具，不加 interop 用例。
- **契约**：`scp.events.schema.json`、`scp.result.schema.json` 的新增字段都要有断言。

## 6. 留给实现者的

- dcm4che 的 `AbstractDicomService`、`BasicMPPSSCP`、N-EVENT-REPORT 发送方式等具体用法。
- 内存中 MPPS 的数量上限：按现场规模，几千条以内，不做淘汰。
- Web 界面列表的具体样式，沿用现有面板风格。
- 现场使用说明中新增小节的措辞。
