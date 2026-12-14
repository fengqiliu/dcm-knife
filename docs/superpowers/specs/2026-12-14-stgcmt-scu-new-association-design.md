# 存储承诺客户端：接收另开关联的回报

承接 [存储承诺客户端](2026-12-14-stgcmt-scu-design.md)。`commit` 目前只在原关联等 N-EVENT-REPORT，遇到收到 N-ACTION 响应后断开、稍后另开关联回报的 PACS，只能等到超时，结果未知。本设计让客户端在等待期间同时监听一个端口，原关联和新关联哪条先送来本次交易的回报就用哪条。

## 方案

| 方案 | 取舍 |
|---|---|
| **A. 两条路都等**（采用） | 配了回连端口就监听，原关联照常等。不用事先知道 PACS 的回报方式，现场最省事 |
| B. 显式 `--reply same\|new` | 行为可预测，但工程师常不清楚 PACS 用哪种方式，选错就超时 |
| C. 常驻回连服务 | 可接收任意时间的回报，但要管理后台进程和多交易，超出单次调试工具的范围 |

## 行为

- 回连端口取 `--listen-port <端口>`，没给时取 `config/settings.json` 的 `commitListenPort`；两者都没有或为 0 时不监听，行为与现在相同。
- 监听在 N-ACTION 之前开始，绑定所有网卡，AE Title 与本次 Calling AE 相同；回报到达、超时、停止或出错后立即停止。端口被占用时返回 `PORT_IN_USE`（退出码 2），不发 N-ACTION。
- 监听端接受存储承诺 Push Model（PACS 带角色选择请求 SCP 角色，或不带角色选择）和 C-ECHO，便于 PACS 管理员测通。Called AE 不符时拒绝关联。不限制对方 IP 和 Calling AE，因为 PACS 回报时常用另一个 AE。
- 新关联上的 N-EVENT-REPORT 若 Transaction UID 不是本次交易（例如之前超时请求的迟到回报），回 `0x0110` 并继续等待；其余校验与原关联相同，不合格时结果未知。
- 监听时，原关联被 PACS 断开不再立即报 `PEER_CLOSED`，而是继续等待新关联，直到 `--report-timeout`。超时说明提示核对 PACS 中登记的本机 AE、IP 和端口。
- 新关联的诊断报告写入诊断日志（Web“诊断日志”页可见）。命令结果的 `diagnosis` 仍是原关联的报告。
- 结果新增 `listenPort`（监听时）、`reportVia`（`same` 或 `new`）和 `reportFrom`（`AE@IP`），后两项只在收到有效回报时出现。

## Web 与 MCP

- `POST /api/tasks/commit` 新增可选 `listenPort`（0–65535），没给时取设置。界面在回报超时旁加“回连端口”输入框，留空按设置；结果显示回报经由原关联还是新关联。
- 同时运行的两个承诺任务使用同一端口时，后一个返回 `PORT_IN_USE`。
- MCP 工具 `commit` 自动获得 `listen_port` 参数。

## 不做

- 常驻监听和跨次请求的回报关联；按 IP 或 AE 白名单限制回连方。
- 设置页面（`commitListenPort` 手工写入 `settings.json`）。

## 验证

用回环 Storage SCP 的 `--commit-reply new --commit-reply-port` 验证经新关联收到回报；端口占用时不发请求；迟到的其他交易回报被忽略；原关联断开后仍能经新关联收到回报；未配置端口时行为不变。
