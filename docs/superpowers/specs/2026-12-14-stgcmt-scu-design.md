# Storage Commitment 客户端设计

承接 [模拟端设计](2026-12-13-stgcmt-mpps-design.md) 的客户端方向。命令行、Web 和 MCP 共用原关联存储承诺客户端。新关联回调需要另外设计监听地址、对端限制和事务生命周期。MPPS 客户端留待后续任务。

## 行为

- `commit <节点> <文件或目录>...` 只读文件头。按实例 UID 合并相同引用，拒绝同一实例对应不同类、无效 UID、空清单和无法识别的文件。跳过 DICOMDIR 并计数。单次最多 100,000 个不同实例。
- 沿用生产节点确认、MCP 根目录限制和关联诊断。每次生成新 Transaction UID。发起一次 N-ACTION，不发影像、不删除文件、不自动重试。
- N-ACTION 成功后在原关联等 N-EVENT-REPORT，独立等待时间由 `--report-timeout` 控制。取消、断开、超时、错误回报都保持承诺结果未知。
- 验证回报的 SOP 对象、交易、事件类型、成功和失败序列。每个请求的类与实例组合必须恰好出现一次，失败项必须有原因。仅完整成功退出 0，部分或全部失败退出 1。结果保留计数和前 1000 条失败详情，未知时省略回报结果。

## Web 入口

- `#/send` 与 `#/commit` 共用节点和文件选择。切换时清空待确认请求，两个操作独立提交，各自展示任务历史。
- `POST /api/tasks/commit` 接受 `node`、`inputs` 和可选的 `reportTimeout`（1–86400 秒，默认 60）。目标或同地址节点标为生产时，首次返回 HTTP 409 和 `confirmationNode`。用户输入匹配的节点名后以 `confirmProduction` 重新提交，服务端再次校验。
- HTTP 202 返回任务快照。轮询 `GET /api/tasks/{id}`，N-ACTION 成功后可读到 `result.transactionUid`，收到有效回报后才有 `result.report`。部分失败保留完整计数与失败明细。调用 `POST /api/tasks/{id}/stop` 可停止等待。

## 验证

使用合成影像与回环 Storage SCP 验证发送、承诺、缺失实例及延迟回报。独立测试畸形回报、参数、生产确认、MCP 限制和结构化输出。现场互通需另验。
