# DICOM TLS 客户端设计

原设计（`2026-12-11-dcm-knife-design.md` §7）把 DICOM TLS 留到第二版，节点配置预留了 `tls` 字段。本设计让 dcmknife 作为客户端连接只开 TLS 端口的 PACS、RIS：所有主动发起的关联（echo、find、store、move、get、commit、mpps）都可以走 TLS。模拟服务端的 TLS 监听不在本次范围。

## 方案

| 方案 | 取舍 |
|---|---|
| **A. 默认校验证书链，可导入医院 CA，可显式关闭校验**（采用） | 安全默认；私有 CA 放进目录即可；自签名或证书过期时临时加开关排查 |
| B. 默认不校验 | 最容易连通，但工具变成了 TLS 中间人测试的盲区，也养成坏习惯 |
| C. 每个节点各自配置信任库和客户端证书 | 最灵活，但配置项多，现场很少有一台电脑同时对接多个私有 CA |

## 配置

- 节点：`tls: {"enabled": true, "insecure": false}`。`node add ... --tls [--tls-insecure]`；Web 节点表单加“使用 TLS”“不校验证书”两个勾选项。旧配置中的 `{"enabled": false}` 照常读取。
- 临时地址和临时覆盖：网络命令加 `--tls`、`--tls-insecure`，对节点名和 `AE@主机:端口` 都生效（只能打开，不能关闭节点上的 TLS）。
- 信任：JDK 自带根证书，加上便携目录 `config/tls/ca/` 下的全部 `.pem`、`.crt`、`.cer`（PEM 或 DER，可含多张）。
- 客户端证书（对方要求双向 TLS 时）：`config/tls/client.p12`，密码取环境变量 `DCMKNIFE_TLS_PASSWORD`，未设置时按空密码。不把密码写进配置文件。
- 协议：TLS 1.3 和 1.2，加密套件用 JDK 默认值。不校验主机名：医院 PACS 证书常按 IP 签发或没有 SAN；诊断中列出对方证书主题，由工程师核对。

## 诊断

- 关联诊断报告新增 `tls`：协议、加密套件、对方证书主题、签发者、有效期止、是否跳过校验。证书校验失败时也记录对方出示的证书，便于判断该导入哪张 CA。
- 新增错误码（只追加）：
  - `TLS_UNTRUSTED_CERTIFICATE`：对方证书不受信任或已过期。提示把医院 CA 放进 `config/tls/ca/`，或临时加 `--tls-insecure`。
  - `TLS_CLIENT_CERT_REQUIRED`：对方要求客户端证书，本机没有或对方不认。提示配置 `config/tls/client.p12`。
  - `TLS_HANDSHAKE_FAILED`：其他握手失败，例如协议或套件不匹配、对方端口不是 TLS。
- 加 `--tls-insecure` 或节点 `insecure: true` 时，结果加警告 `TLS_INSECURE`，文字输出和 Web 都醒目提示。
- 文本诊断和 Web 诊断页显示 TLS 一节。

## 影响面

- `ScuConnector` 在需要时另建一个 TLS 本地连接；证书材料从诊断存储所在的便携目录读取，所有现有调用点无需改动。没有便携目录时只用 JDK 根证书。
- 发送任务记录中的节点摘要带上 TLS 设置，续传仍走 TLS；`store` 结果的 `node` 可出现 `tls`。
- 存储承诺回连监听和模拟服务端仍是明文，文档中说明。

## 不做

- 模拟服务端的 TLS 监听、主机名校验开关、按节点配置信任库、TLS 1.1 及以下。

## 验证

测试时用 keytool 生成自签名服务端证书和客户端证书，起回环 TLS SCP：信任时 echo 成功且诊断含证书主题；不信任时报 `TLS_UNTRUSTED_CERTIFICATE` 并记录对方证书；`--tls-insecure` 成功并有警告；要求客户端证书时无证书报 `TLS_CLIENT_CERT_REQUIRED`，配置后成功；TLS 连明文端口报 `TLS_HANDSHAKE_FAILED`；store 续传保持 TLS；节点增删改与 Web 表单。
