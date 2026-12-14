# MPPS 客户端设计

承接 [模拟端设计](2026-12-13-stgcmt-mpps-design.md) 与 [存储承诺客户端](2026-12-14-stgcmt-scu-design.md)。dcmknife 扮演检查设备，按已拍影像向 RIS 上报 MPPS，用来排查"检查做完了，RIS 状态没变"。命令行、Web 和 MCP 共用一个客户端。

## 方案

| 方案 | 取舍 |
|---|---|
| **A. 从影像文件生成**（采用） | 影像头已有患者、检查、Accession 和序列信息，`gen` 或设备产出的文件可直接用；Performed Series 与实际影像一致，和 `commit` 的用法相同 |
| B. 先查工作列表再选预约 | 更像真实设备，但要同时配置 MWL 节点并做选择界面；工作列表数据可先用 `find --level MWL` 取得，再用 `gen` 生成影像，A 已能覆盖 |
| C. 手写 JSON 模板 | 最灵活，但现场要自己拼 30 多个属性，容易写错，诊断价值低 |

## 行为

- `mpps <节点> <文件或目录>... [--status completed|discontinued|in-progress]`，默认 `completed`。只读文件头，不修改、不发送影像。
- 输入沿用 `commit` 的规则：拒绝无法识别的文件和无效 UID，跳过 DICOMDIR 并计数，按实例 UID 合并重复，最多 100,000 个实例，清单为空时报参数错误。所有实例须属于同一 Study Instance UID 和同一 Patient ID，否则报参数错误（一条 MPPS 只描述一次检查）。
- 一条关联内依次发 N-CREATE（`IN PROGRESS`）和 N-SET（`COMPLETED` 或 `DISCONTINUED`）；`in-progress` 只发 N-CREATE。每次生成新的 MPPS SOP Instance UID。不自动重试。
- N-CREATE 按 PS3.4 F.7.2 填写：患者信息、Study ID、Study Description 取自第一个文件；Scheduled Step Attributes Sequence 一项，含 Study Instance UID、Accession Number，以及文件 Request Attributes Sequence 第一项中的 Requested Procedure ID、Scheduled Procedure Step ID 和描述（没有时留空）；Performed Station AE Title 为本机 AE；开始时间为发送时间；Modality 取实例数最多的模态；其余 2 类属性留空。字符集沿用第一个文件的 Specific Character Set。
- N-SET 带结束时间和 Performed Series Sequence：每个序列一项，含序列描述、协议名、操作者、执行医生，影像（有 Rows）进 Referenced Image Sequence，其余（SR、KO、PR 等）进 Referenced Non-Image Composite SOP Instance Sequence。
- 成功或警告状态（`0x0000`、`0xB000`–`0xBFFF`、`0x0107`、`0x0116`）视为受理，继续下一步。N-CREATE 失败时不发 N-SET；N-SET 失败时说明 MPPS 停在 `IN PROGRESS`，并给出 SOP Instance UID 供核对 RIS 日志。失败信息带状态码中文说明和对方的 Error Comment。
- 沿用生产节点确认（`--confirm-production`）、MCP 根目录限制和关联诊断。仅全部受理退出 0，DIMSE 失败退出 1。停止时中止关联，结果保留已发出的步骤。
- 结果：`sopInstanceUid`、`performedProcedureStepId`、`requestedStatus`、`studyInstanceUid`、`accessionNumber`、`instances`、`series`、`duplicates`、`skippedDicomdir`，以及 `create`、`set` 两步的状态（`hex`、`category`、`messageZh`、`hintZh`，未发出的步骤省略）。不输出患者姓名和 ID。

## Web 入口

- 新增 `#/mpps`，与 `#/send`、`#/commit` 共用节点和文件选择，可选最终状态，各自展示任务历史。
- `POST /api/tasks/mpps` 接受 `node`、`inputs`、`status`（`COMPLETED`、`DISCONTINUED`、`IN PROGRESS`）。生产节点首次返回 HTTP 409 和 `confirmationNode`，用户输入节点名后以 `confirmProduction` 重新提交。HTTP 202 返回任务快照，轮询 `GET /api/tasks/{id}` 取结果。

## 不做

- 先 N-CREATE、隔一段时间再 N-SET 的分步上报，以及分两条关联发送。
- 从工作列表直接选预约、手工覆盖属性（可先用 `edit` 改文件）。
- MPPS 故障模拟（缺属性、错状态）。

## 验证

用合成影像和回环 MWL SCP（开启 MPPS）验证：完成和中止两种流程被受理，模拟端对照工作列表命中且检查结果没有错误；只发 N-CREATE；N-CREATE 被拒时不发 N-SET；多个检查或患者的输入被拒绝；生产确认、MCP 路径限制和结构化输出。
