# dcm-knife Antigravity (AGY) Agent 开发说明

本文件为 `dcm-knife` 仓库的 Antigravity (AGY) 项目级开发说明，与 [AGENTS.md](AGENTS.md) 协同生效。修改代码或执行构建前，请先遵循下列模块边界、契约与环境约定。

## 1. 模块架构与职责边界

项目采用 Maven 多模块结构（JDK 21 + Maven 3.9 + Node.js 24），各模块职责如下：

- **`knife-core`**（`src/main/java/io/dcmknife/core/`）
  基于 `dcm4che` 实现核心 DICOM 能力：Tag 解析与编辑、脱敏、测试数据生成、字符集诊断、缩略图渲染、SCU 网络操作（C-ECHO / C-FIND / C-STORE / C-MOVE / C-GET / Storage Commitment）、SCP 模拟（Storage / MWL / QR）以及配置管理。
- **`knife-server`**（`src/main/java/io/dcmknife/server/`）
  为 Web 界面提供本地 HTTP API，封装任务调度、诊断报告与文件/节点交互接口。
- **`knife-cli`**（`src/main/java/io/dcmknife/cli/`）
  基于 `picocli` 的命令行入口、文本/JSON/JSONL 输出格式化以及 `mcp` 服务实现（`cli/mcp/`）。CLI 契约与输出 schema 位于 `src/main/resources/schemas/`。
- **`knife-ui`**（`knife-ui/src/`）
  基于 Vue 3 + Vite 的前端界面（页面组件如 `SendPage.vue`、`QueryPage.vue`、`ScpPage.vue`、`NodesPage.vue`、`FilesPage.vue`、`BatchPage.vue`、`DiagnosisPage.vue` 等），由 Maven 构建过程调用 `npm` / `vite build` 编译。
- **`knife-dist`**（`knife-dist/`）
  基于 `jlink` 的跨平台便携运行时打包、Windows/Linux 启动脚本、冒烟测试脚本（`scripts/`）及现场使用文档（`docs/`）。
- **`docs/superpowers/`**
  设计文档、实现计划与阶段验收记录（如 `phase2-acceptance-*.md`、`phase3-acceptance-*.md`）。

## 2. 核心开发约定

- **分层原则**：所有 DICOM 协议解析、文件读写与网络关联逻辑必须保留在 `knife-core`；参数解析与输出展示留在 `knife-cli`；Web API 适配留在 `knife-server`。
- **CLI 与 Schema 契约**：
  - 严禁破坏既定 CLI 退出码，保持结构化 `stdout`（JSON / JSONL）与诊断 `stderr` 严格分离。
  - 新增或变更命令输出、事件字段或错误码时，必须同步更新 `knife-cli/src/main/resources/schemas/` 下对应的 `*.schema.json`，并更新契约测试。
- **防误操作与数据安全**：
  - 涉及向生产节点执行 `store`、`move`、`commit` 等写操作时，必须保留 `--confirm-production` 等二次确认保护。
  - 修改文件默认写入新目录，原地覆盖需保留 `.bak`；MCP 默认遮蔽患者敏感字段并限制访问目录边界。
- **代码风格与测试**：
  - Java 代码遵循 UTF-8、2 空格缩进、小写包名、PascalCase 类名、lowerCamelCase 方法/字段名。
  - 使用 JUnit 5 与 AssertJ：单元测试命名为 `*Test`（Surefire），集成测试命名为 `*IT`（Failsafe）。
  - 合成测试数据优先复用 `TestDicom`，网络测试使用 loopback peer；`scale`（十万实例）与 `interop`（DCMTK 互通）默认排除，按需通过 `-Pscale` 或 `-Pinterop` 启用。

## 3. 常用构建与验证命令

在仓库根目录执行：

```powershell
# 全量构建并运行默认单元测试与集成测试
mvn -B -ntp verify

# 仅运行 CLI 输出契约测试（含依赖模块）
mvn -pl knife-cli -am test -Dtest=OutputContractTest -Dsurefire.failIfNoSpecifiedTests=false

# 仅构建前端资源
npm --prefix knife-ui run build

# 打包五平台便携 ZIP（需先准备 JDK）
sh knife-dist/scripts/fetch-jdks.sh
mvn -B -ntp -Pdist -DskipTests package
```

冒烟与专项验证脚本位于 `knife-dist/scripts/`：
- 启动器检查：`knife-dist\scripts\smoke.cmd <zip>`（Windows）或 `sh knife-dist/scripts/smoke.sh <zip>`（Linux/macOS）
- 界面 / QR / 压缩预览 / MCP 验证：`phase2-smoke.py`、`phase3-smoke.py`、`mcp-trial.py`

## 4. AGY 工具链与 Windows 沙箱注意事项

- **Java / Maven 执行**：在 Windows 受限沙箱内直接调用 `java.exe`（如 `D:\Program Files\Java\jdk-21\bin\java.exe`）可能触发 `Access is denied` 或进程阻塞。运行 `mvn` 构建、测试或 `java` 命令时，若沙箱受限，请改用非沙箱模式执行。
- **Git 目录权限提示**：若 `git` 报 `dubious ownership`，可按需使用 `git -c safe.directory=E:/Workspace/AI/dcm-knife <cmd>` 或在本地配置 `safe.directory`。
- **团队扩展定制**：如需为本仓库新增 AGY 专用技能或细分目录规则，可按 Antigravity 规范添加至 `.agents/skills/<skill-name>/SKILL.md` 或对应子目录的 `GEMINI.md` / `AGENTS.md`。
