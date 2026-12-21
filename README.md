# dcm-knife

[![CI](https://github.com/fengqiliu/dcm-knife/actions/workflows/ci.yml/badge.svg)](https://github.com/fengqiliu/dcm-knife/actions/workflows/ci.yml)
[![Nightly](https://github.com/fengqiliu/dcm-knife/actions/workflows/nightly.yml/badge.svg)](https://github.com/fengqiliu/dcm-knife/actions/workflows/nightly.yml)

dcm-knife 是面向 RIS/PACS 实施工程师的 DICOM 调试工具。可通过命令行、Web 界面或 MCP 检查文件、模拟设备与服务端、排查网络协商和归档问题。各平台的 ZIP 自带 Java 运行环境，解压到可写目录即可离线使用。

## 功能

- **看文件**：完整 tag 树（含私有 tag、序列嵌套）、传输语法、文件元信息、字符集诊断与修复，首帧缩略图（含无损 JPEG、JPEG-LS、JPEG 2000、JPEG XL）。
- **改文件**：单个/批量修改 tag、脱敏，按内置或文件模板生成分层测试数据（`gen`），无损压缩为 JPEG XL 并逐帧核对像素（`transcode`）。
- **网络调试**：C-ECHO、C-FIND（Patient/Study/Series/Image 与 Modality Worklist）、C-STORE（批量、可续传）、C-MOVE、C-GET、存储承诺（`commit`）和 MPPS 上报（`mpps`）。
- **HL7 v2**：按段和字段查看消息并诊断中文编码（`hl7 dump`），用 MLLP 发送并解释应答（`hl7 send`），模拟接收端（`scp hl7`，可模拟拒收和不应答）。
- **模拟服务端**：Storage SCP（含存储承诺回报和故障模拟）、MWL SCP（JSON/CSV 驱动，接收 MPPS 并与工作列表对照）、Query/Retrieve SCP（基于本地目录的 SQLite 索引）。
- **协商诊断**：每次关联输出可读的诊断报告，附中文原因和排查建议。
- **DICOM TLS**：节点加 `--tls`（或命令临时加 `--tls`）即可连接 TLS 端口；信任 JDK 根证书和 `config/tls/ca/` 中的医院 CA，支持客户端证书，诊断列出对方证书。
- **自动化**：`--format json` 输出单个结果，`--format jsonl` 逐行输出事件和最终结果。用 `capabilities` 查看命令、参数与错误码，用 `schema commit` 查看存储承诺结果格式。
- **防误操作**：向生产节点发送、请求存储承诺、上报 MPPS，或向生产主机发送 HL7 消息需要单独确认。修改默认写入新目录，原地覆盖自动保留 `.bak`。

## 支持的平台

| ZIP | 系统 |
|---|---|
| `win-x64` | Windows 10/11 x64 |
| `linux-x64` | Linux x86_64 |
| `linux-aarch64` | Linux ARM64（如鲲鹏、飞腾服务器） |
| `mac-aarch64` | macOS Apple 芯片（不提供 Intel 版） |

macOS 包未经 Apple 公证，首次运行前在解压目录执行 `xattr -dr com.apple.quarantine .`。英文等非中文 Windows 请解压到只含英文字母、数字和空格的路径。

## 快速开始

在解压目录打开终端。下文用 `dcmknife` 代指启动脚本，Windows PowerShell 请用 `.\dcmknife.cmd`，Linux 和 macOS 请用 `./dcmknife`。

### 启动 Web 界面

```sh
dcmknife version
dcmknife ui --port 18080
```

打开[本机界面](http://127.0.0.1:18080/)。默认仅监听本机，无需登录。省略 `--port` 时系统自动分配端口，以终端输出的地址为准。加 `--no-open` 可只输出地址。保持终端运行，按 `Ctrl+C` 停止服务。

Windows x64 上也可以使用原生窗口：把附加包 `dcmknife-shell-<版本>-win-x64.zip` 解压到 `dcmknife.cmd` 所在目录，双击 `dcmknife-ui.exe`。支持拖入文件和目录，关闭窗口即停止服务。

也可以用安装程序 `dcmknife-setup-<版本>-win-x64.exe`，它包含主包和原生窗口，只为当前用户安装，不需要管理员权限。升级保留配置和数据，卸载时默认也保留。

1. 在“节点管理”中添加测试 PACS，填写 AE Title、主机和端口，点击“Echo”测试连接。
2. 在“发送”页选择文件或目录和目标节点。发送完成后点击“请求存储承诺 →”，当前选择会保留。
3. 也可从顶部导航直接进入[存储承诺](http://127.0.0.1:18080/#/commit)，选择已发送的文件，核对节点后提交。页面显示交易 UID、成功数和失败数，可按实例 UID 筛选失败明细并查看关联诊断。

### 在本机验证发送与存储承诺

无需连接医院 PACS。用两个终端进入同一目录，确认端口 `11112` 空闲，并为合成影像使用新的输出目录。

**终端一**启动模拟 PACS，保持运行直到收到回报。

```sh
dcmknife scp store --bind 127.0.0.1 --aet TESTPACS --port 11112 --commit-reply same
```

**终端二**生成 2 个 CT 实例，发送后向同一节点请求存储承诺。

```sh
dcmknife gen --template builtin:CT --instances 2 -o test-ct
dcmknife store TESTPACS@127.0.0.1:11112 test-ct
dcmknife commit TESTPACS@127.0.0.1:11112 test-ct --format json
```

预期 `ok` 为 `true`，`result.report.succeeded` 为 `2`，`result.report.failed` 为 `0`。验证结束后在终端一按 `Ctrl+C`。

`commit` 只发送实例引用，不重传或删除影像。模拟端回报仅供联调。

- **请求已受理**　N-ACTION 返回 `0x0000` 后，客户端在原关联等待 N-EVENT-REPORT。默认等待 60 秒，可用 `--report-timeout` 调整。PACS 另开关联回报时加 `--listen-port <端口>`（或在 `config/settings.json` 写入 `commitListenPort`），两条路先到的回报为准；需在 PACS 登记本机 AE、IP 和该端口。
- **部分或全部失败**　查看 `result.report.failures` 中的实例 UID、原因码和排查建议。例如 `274`（`0x0112`）表示对端找不到该实例。
- **结果未知**　缺少 `result.report` 时请保留影像。若已有交易 UID，请用 `result.transactionUid` 核查 PACS 日志。

### 在本机验证 MPPS 上报

终端一先生成示例工作列表，再启动模拟 RIS（MWL SCP 默认接收 MPPS）；终端二按合成影像上报一次完成的检查。

```sh
dcmknife scp mwl --init-sample
dcmknife scp mwl --bind 127.0.0.1 --aet TESTRIS --port 11113 --format jsonl
```

```sh
dcmknife gen --template builtin:CT --instances 2 -o test-mpps
dcmknife mpps TESTRIS@127.0.0.1:11113 test-mpps --format json
```

预期 `result.create.hex` 和 `result.set.hex` 均为 `0x0000`。所选文件须属于同一检查；`--status discontinued` 上报中止，`--status in-progress` 只发 N-CREATE。终端一的 `mpps_received` 事件给出模拟端的检查结果，合成影像不在示例工作列表中，会提示未排程。Web 界面从顶部导航进入“MPPS”。

### 在本机验证 HL7 收发

终端一启动模拟接收端；终端二查看并发送一个 HL7 消息文件（以 `MSH` 段开头）。

```sh
dcmknife scp hl7 --bind 127.0.0.1 --port 2575
```

```sh
dcmknife hl7 dump order.hl7
dcmknife hl7 send 127.0.0.1:2575 order.hl7
```

预期显示“接受 1”，消息原样保存在 `data/hl7/`。加 `--ack ae`、`--ack ar` 或 `--ack none` 可模拟对方出错、拒收或不应答。`hl7 dump` 会对照 MSH-18 与实际内容，指出中文乱码的原因。没有收到有效应答时结果为“未知”，请先在对方系统核对，不要直接重发。HL7 以明文传输，不支持 TLS。

### 测试 PACS 是否支持 JPEG XL

```sh
dcmknife transcode 影像目录 --to jxl-lossless -o jxl-out
dcmknife store pacs jxl-out
```

压缩不改动原文件和实例 UID，像素核对一致才写出。PACS 不支持时，`store` 会提示对方不接受传输语法 `1.2.840.10008.1.2.4.110`。已是 JPEG XL、可能有损或没有像素数据的文件会跳过。

### 连接已有测试节点

将示例中的地址、AE Title 和查询条件换成已授权的测试环境参数。

```sh
dcmknife node add pacs PACS@192.168.1.20:104
dcmknife echo pacs
dcmknife find pacs --level STUDY -k PatientID=12345 --format json
```

对生产节点执行 `store`、`move`、`commit` 或 `mpps` 时，每次都要提供 `--confirm-production <生产节点名>`。使用同地址的临时节点或别名也要核对生产节点名。`hl7 send` 只比较主机，发往生产主机的任何端口都要确认。

### MCP 与数据目录

`dcmknife mcp --root <测试目录>` 通过标准输入输出提供 MCP 服务。默认遮蔽患者姓名、ID 等身份字段，文件访问限于指定目录及工作目录下的 `data/`。HL7 消息只返回消息头中的路由字段，正文全部遮蔽。向生产节点发送、请求承诺、上报 MPPS 或发送 HL7 消息需要人工确认。

在 Windows 上向 Claude Code 添加工具时，将下面的路径替换为实际解压目录和测试目录。更多选项及 Claude Desktop 配置见[现场使用说明](knife-dist/docs/现场使用说明.md)第 5.1 节。

```powershell
claude mcp add dcmknife -- "C:\dcmknife\dcmknife.cmd" mcp --root "D:\DICOM-Test"
```

便携版默认在解压目录保存 `config/`、`data/` 和 `logs/`。使用 `--home <目录>` 可指定工作目录。收图、诊断日志和脱敏映射表可能含敏感信息，请按现场要求保管。

## 从源码构建

在仓库根目录使用 JDK 21、Maven 3.9 和 Node.js 24（与 CI 一致）。Maven 会调用 npm 安装前端依赖并构建 Vue 界面。

```sh
mvn -B -ntp verify                        # 构建并运行单元测试和集成测试
sh knife-dist/scripts/fetch-jdks.sh       # 下载四个平台的 JDK（用于 jlink）
mvn -B -ntp -Pdist -DskipTests package    # 在 knife-dist/target/ 生成四个 zip 和 .sha256
```

原生窗口附加包在 Windows 上单独构建，需要 Rust（MSVC 工具链）和 Python 3.11+：

```sh
cargo test --locked --manifest-path knife-shell/Cargo.toml
cargo build --release --locked --manifest-path knife-shell/Cargo.toml
python knife-dist/scripts/package-shell.py
python -B knife-dist/scripts/shell-smoke.py <主包 win-x64.zip> <附加包 zip>
```

安装程序由上面两个 ZIP 制成，需要 NSIS 3（`winget install NSIS.NSIS`）：

```sh
python knife-dist/scripts/package-installer.py <主包 win-x64.zip> <附加包 zip>
python -B knife-dist/scripts/installer-smoke.py <dcmknife-setup exe>    # 会短暂安装到临时目录再卸载
```

发行包冒烟测试脚本位于 [`knife-dist/scripts/`](knife-dist/scripts/)。

- 在仓库根目录执行 `knife-dist\scripts\smoke.cmd <zip>`（Windows）或 `sh knife-dist/scripts/smoke.sh <zip>`（Linux、macOS）检查启动器。
- 界面与 QR 使用 `phase2-smoke.py` 和 `phase3-smoke.py`，压缩预览和 JPEG XL 压缩使用 `phase3-smoke.py <zip> --codecs`。
- 用 `python -B knife-dist/scripts/mcp-trial.py <zip>` 验证 MCP 生产确认、存储承诺、取消与遮蔽。需要 Python 3.11+ 和 ZIP 旁的 `.sha256` 文件。

可选测试：`-Pscale`（十万文件规模），`-Pinterop`（DCMTK 互通，需设置 `DCMTK_BIN`，worklist 场景另需 `DCMTK_WLM_DIR`）。

## 持续集成

- **CI**（每次推送和 PR）：在 Ubuntu、Windows、macOS 上运行 `verify`；在 Ubuntu 上一次打出四个 zip；再在四个平台各自的机器上运行冒烟测试；在 Windows 上构建并检查原生窗口附加包和安装程序。产物 `zips`、`shell` 和 `installer` 保留 7 天，可在 Actions 页面下载。
- **Nightly**（每天北京时间 2:00，可手动触发）：DCMTK 互通测试和十万实例规模测试。

## 项目结构

| 模块 | 内容 |
|---|---|
| `knife-core` | 基于 dcm4che 的 DICOM 文件、网络和配置服务，以及 HL7 v2 收发 |
| `knife-server` | 界面使用的 HTTP API |
| `knife-cli` | picocli 命令、文本与结构化输出、JSON Schema |
| `knife-ui` | Vue 3 + Vite 界面 |
| `knife-shell` | Windows 原生窗口外壳（Tauri，独立的 Cargo 工程） |
| `knife-dist` | jlink 运行时、启动脚本、打包、冒烟脚本和现场使用说明 |

设计、计划和验收记录在 [`docs/superpowers/`](docs/superpowers/)，贡献约定见 [`AGENTS.md`](AGENTS.md)。第三方组件及许可见 [`THIRD-PARTY-NOTICES.md`](knife-dist/docs/THIRD-PARTY-NOTICES.md)。

工具仅用于对接调试，缩略图不用于诊断。
