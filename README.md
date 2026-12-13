# dcm-knife

[![CI](https://github.com/fengqiliu/dcm-knife/actions/workflows/ci.yml/badge.svg)](https://github.com/fengqiliu/dcm-knife/actions/workflows/ci.yml)
[![Nightly](https://github.com/fengqiliu/dcm-knife/actions/workflows/nightly.yml/badge.svg)](https://github.com/fengqiliu/dcm-knife/actions/workflows/nightly.yml)

RIS/PACS 对接调试用的 DICOM 工具，面向到医院现场的实施工程师。命令行为主，附带浏览器界面；每个平台一个 zip，内带 Java 运行环境，解压即用，不需要安装、联网或管理员权限。

## 功能

- **看文件**：完整 tag 树（含私有 tag、序列嵌套）、传输语法、文件元信息、字符集诊断与修复，首帧缩略图（含无损 JPEG、JPEG-LS、JPEG 2000）。
- **改文件**：单个/批量修改 tag、脱敏，按内置或文件模板生成分层测试数据（`gen`）。
- **SCU**：C-ECHO、C-FIND（Patient/Study/Series/Image 与 Modality Worklist）、C-STORE（批量、可续传）、C-MOVE、C-GET。
- **模拟服务端**：Storage SCP（含存储承诺回报和故障模拟）、MWL SCP（JSON/CSV 驱动，接收 MPPS 并与工作列表对照）、Query/Retrieve SCP（基于本地目录的 SQLite 索引）。
- **协商诊断**：每次关联输出可读的诊断报告，附中文原因和排查建议。
- **界面**：`dcmknife ui` 在浏览器中提供以上功能的表单化操作。
- **可被 Agent 调用**：所有命令非交互运行，`--format json/jsonl` 输出稳定的结构化结果，`capabilities` 和 `schema` 命令描述命令、参数与错误码。
- **MCP 服务**：`dcmknife mcp` 让 Claude Code、Claude Desktop 等 Agent 把命令当作工具直接调用（如 `claude mcp add dcmknife -- <解压目录>\dcmknife.cmd mcp --root <目录>`，配置方法见现场使用说明 5.1），默认遮蔽患者身份信息，文件访问限定在 `--root` 指定的目录和便携目录下的 `data`，向生产节点发送需要人确认。
- **防误操作**：节点可标记为生产，向生产节点发送必须显式确认；修改默认写到新目录，原地覆盖自动保留 `.bak`。

## 支持的平台

| ZIP | 系统 |
|---|---|
| `win-x64` | Windows 10/11 x64 |
| `linux-x64` | Linux x86_64 |
| `linux-aarch64` | Linux ARM64（如鲲鹏、飞腾服务器） |
| `mac-x64` | macOS Intel |
| `mac-aarch64` | macOS Apple 芯片 |

macOS 包未经 Apple 公证，首次运行前在解压目录执行 `xattr -dr com.apple.quarantine .`。英文等非中文 Windows 请解压到只含英文字母、数字和空格的路径。

## 快速开始

```sh
# Windows：dcmknife.cmd ...；Linux / macOS：./dcmknife ...
dcmknife version
dcmknife node add pacs PACS@192.168.1.20:104
dcmknife echo pacs
dcmknife find pacs --level STUDY -k PatientID=12345 --format json
dcmknife scp store --port 11112 --duration 600
dcmknife ui
```

完整用法见随包附带的[现场使用说明](knife-dist/docs/现场使用说明.md)。

## 从源码构建

需要 JDK 21、Maven 3.9 和 Node.js（界面由 Maven 调用 npm 构建）。

```sh
mvn -B -ntp verify                        # 构建并运行单元测试和集成测试
sh knife-dist/scripts/fetch-jdks.sh       # 下载五个平台的 JDK（用于 jlink）
mvn -B -ntp -Pdist -DskipTests package    # 在 knife-dist/target/ 生成五个 zip 和 .sha256
```

冒烟测试：Windows 用 `knife-dist/scripts/smoke.cmd <zip>`，Linux 和 macOS 用 `sh knife-dist/scripts/smoke.sh <zip>`；界面、QR 和压缩预览用 `phase2-smoke.py`、`phase3-smoke.py`。

可选测试：`-Pscale`（十万文件规模），`-Pinterop`（DCMTK 互通，需设置 `DCMTK_BIN`，worklist 场景另需 `DCMTK_WLM_DIR`）。

## 持续集成

- **CI**（每次推送和 PR）：在 Ubuntu、Windows、macOS 上运行 `verify`；在 Ubuntu 上一次打出五个 zip；再在五个平台各自的机器上运行冒烟测试。zip 作为构建产物 `zips` 保留 7 天，可在 Actions 页面下载。
- **Nightly**（每天北京时间 2:00，可手动触发）：DCMTK 互通测试和十万实例规模测试。

## 项目结构

| 模块 | 内容 |
|---|---|
| `knife-core` | 基于 dcm4che 的 DICOM 文件、网络和配置服务 |
| `knife-server` | 界面使用的 HTTP API |
| `knife-cli` | picocli 命令、文本与结构化输出、JSON Schema |
| `knife-ui` | Vue 3 + Vite 界面 |
| `knife-dist` | jlink 运行时、启动脚本、打包、冒烟脚本和现场使用说明 |

设计、计划和验收记录在 [`docs/superpowers/`](docs/superpowers/)，贡献约定见 [`AGENTS.md`](AGENTS.md)。第三方组件及许可见 [`THIRD-PARTY-NOTICES.md`](knife-dist/docs/THIRD-PARTY-NOTICES.md)。

工具仅用于对接调试，缩略图不用于诊断。
