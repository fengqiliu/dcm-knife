# CI 流水线 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 每次推送在 GitHub 托管的 Windows、Linux x64/arm64、macOS Intel/Apple 芯片机器上测试、一次打包 5 个 zip 并在对应平台实际运行；每晚跑 DCMTK 互通和规模测试。

**Architecture:** `ci.yml` 三个作业：verify（3 系统矩阵）、package（Ubuntu 一次出 5 个 zip，上传构建产物）、smoke（5 平台矩阵，下载本平台 zip 跑现有冒烟脚本）。`nightly.yml` 两个作业：interop、scale。冒烟脚本先适配 macOS。

**Tech Stack:** GitHub Actions、Maven 3.9、Temurin 21、Node、Python 3.11+、DCMTK（Ubuntu apt）。

**Spec:** `docs/superpowers/specs/2026-12-13-ci-design.md`

## Global Constraints

- 只做检查：不创建 Release，不向外部仓库推送任何包；zip 作为构建产物保留 7 天。
- 不签名、不公证 macOS 包；不自建 runner。
- smoke 必须使用 package 作业打出的 zip，不得在各平台重新打包。
- 规模测试只在 nightly 和手动触发中运行。
- Actions 固定主版本；JDK 用 Temurin 21；同一分支新推送取消旧运行；nightly 定时 `0 18 * * *`（UTC）。
- 冒烟脚本保持只用 Python 标准库和 POSIX sh，现有 Windows、Linux 行为不变。

## Review Focus

- Weasis 仓库（raw.githubusercontent.com）或 Adoptium 限流：缓存命中时不应再访问网络下载 JDK；Maven 仓库缓存覆盖 nroduit 产物。
- macOS runner 上 `unzip` 解压出的 `runtime/bin/java` 必须保留可执行位，且没有隔离属性（CI 下载的产物不带 quarantine）。
- Windows runner 的 `%TEMP%` 是 8.3 短路径、中文路径：`smoke.cmd` 和 Python 脚本已有处理，不要在 workflow 中改写 TEMP。
- `phase2-smoke.py` 启动对外监听的远程模式：在 CI 托管机器上可接受，但端口必须是 0（随机）。
- nightly 中 DCMTK 的 WLM 场景依赖样例 worklist；找不到样例时测试应按现有 Assumption 跳过，而不是失败。

---

### Task 1: 冒烟脚本适配 macOS

**Files:**
- Modify: `knife-dist/scripts/smoke.sh`
- Modify: `knife-dist/scripts/phase3-smoke.py`（第 48 行附近的原生库文件名）

**Interfaces:**
- Produces: `smoke.sh <zip>` 和 `phase3-smoke.py <zip> [--codecs|--scale]` 在 Linux x64/arm64、macOS x64/arm64 上都可运行，输出不变（`SMOKE OK` / `{"status": "PASS", ...}`）。

- [ ] **Step 1: smoke.sh 按 `uname -s` 选择原生库名**

`Darwin` 时为 `libsqlitejdbc.dylib`、`libopencv_java.dylib`，否则 `.so`。存在性检查改用变量；同时检查 OpenCV 库存在。`/proc/<pid>/maps` 检查保留给 Linux；Darwin 上在 scp store 运行期间用 `lsof -p "$SCP_PID"` 断言输出含 `$DK/lib/native/libsqlitejdbc.dylib`（`lsof` 不可用时跳过并打印一行说明）。头部注释更新为支持 Linux 和 macOS。

- [ ] **Step 2: phase3-smoke.py 按 `sys.platform` 选择原生库名**

`win32` → `sqlitejdbc.dll`，`darwin` → `libsqlitejdbc.dylib`，其他 → `libsqlitejdbc.so`。

- [ ] **Step 3: 回归验证（Linux 与 Windows）**

Run: Docker `python:3.13-slim` 中对 linux-x64 zip 执行 `sh smoke.sh`（需先装 unzip，脚本已自带 apt 安装逻辑）和 `python3 phase3-smoke.py`；Windows 上 `smoke.cmd` 与 `python phase3-smoke.py`。
Expected: `SMOKE OK`；`{"status": "PASS", "count": 12}`。macOS 分支由 Task 2 的 CI 在真机上验证。

- [ ] **Step 4: Commit**

```bash
git add knife-dist/scripts/smoke.sh knife-dist/scripts/phase3-smoke.py
git commit -m "test: run the package smoke scripts on macOS"
```

### Task 2: ci.yml

**Files:**
- Create: `.github/workflows/ci.yml`

**Interfaces:**
- Consumes: Task 1 的脚本；`knife-dist/scripts/fetch-jdks.sh`；`mvn -Pdist -DskipTests package` 产出 `knife-dist/target/dcmknife-*-<platform>.zip(.sha256)`。
- Produces: 构建产物 `zips`（5 个 zip + sha256）。

- [ ] **Step 1: 写 workflow**

- 触发：`push`、`pull_request`；`concurrency: ci-${{ github.ref }}`，`cancel-in-progress: true`；`permissions: contents: read`。
- 公共步骤：`actions/checkout@v4`；`actions/setup-java@v4`（temurin 21，`cache: maven`）；`actions/setup-node@v4`（Node LTS）。
- `verify`：矩阵 `ubuntu-latest`、`windows-latest`、`macos-latest`，`fail-fast: false`；`mvn -B -ntp verify`；失败时上传 `**/target/surefire-reports`、`**/target/failsafe-reports`。
- `package`：`ubuntu-latest`；`actions/cache@v4` 缓存 `knife-dist/jdks`，键 `jdks-${{ hashFiles('knife-dist/scripts/fetch-jdks.sh') }}`；`sh knife-dist/scripts/fetch-jdks.sh`；`mvn -B -ntp -Pdist -DskipTests package`；`actions/upload-artifact@v4` 名 `zips`，路径 `knife-dist/target/dcmknife-*.zip*`，`retention-days: 7`。
- `smoke`：`needs: package`；矩阵 include `{os: windows-latest, platform: win-x64}`、`{ubuntu-latest, linux-x64}`、`{ubuntu-24.04-arm, linux-aarch64}`、`{macos-15-intel, mac-x64}`、`{macos-latest, mac-aarch64}`，`fail-fast: false`；`actions/setup-python@v5`（3.12）；`actions/download-artifact@v4` 到 `dist/`；Windows 跑 `knife-dist\scripts\smoke.cmd`，其余 `sh knife-dist/scripts/smoke.sh`；再跑 `phase2-smoke.py`、`phase3-smoke.py`、`phase3-smoke.py --codecs`，参数为 `dist/dcmknife-*-${{ matrix.platform }}.zip`（Windows 下用 pwsh 解析通配符）。

- [ ] **Step 2: 本地语法检查**

Run: `python -c "import yaml,sys; yaml.safe_load(open('.github/workflows/ci.yml'))"`（无 PyYAML 时改用 Node 的 `js-yaml` 或跳过并在 Step 3 以 CI 结果为准）。
Expected: 无异常。

- [ ] **Step 3: Commit**

```bash
git add .github/workflows/ci.yml
git commit -m "build: add CI that tests, packages once and smoke-tests each platform ZIP"
```

### Task 3: nightly.yml

**Files:**
- Create: `.github/workflows/nightly.yml`

- [ ] **Step 1: 写 workflow**

- 触发：`schedule: cron '0 18 * * *'`、`workflow_dispatch`；`permissions: contents: read`。
- `interop`：ubuntu-latest；`sudo apt-get install -y dcmtk`；`DCMTK_BIN=/usr/bin`；WLM 样例：在 `/usr/share` 下查找 DCMTK 自带 worklist 样例（`*.dump` 或 `*.wl`），`.dump` 用 `dump2dcm` 转成 `.wl`，放入 `$RUNNER_TEMP/wlm/DCMKNIFE/`，找到时导出 `DCMTK_WLM_DIR=$RUNNER_TEMP/wlm`，找不到时不设置（场景 5 跳过）；`mvn -B -ntp -Pinterop verify`。
- `scale`：ubuntu-latest，`timeout-minutes: 120`；`mvn -B -ntp -Pscale verify`；之后同 ci.yml 的 package 步骤（含 JDK 缓存）打包，跑 `python3 knife-dist/scripts/phase3-smoke.py knife-dist/target/dcmknife-*-linux-x64.zip --scale`。

- [ ] **Step 2: 本地语法检查**（同 Task 2 Step 2）

- [ ] **Step 3: Commit**

```bash
git add .github/workflows/nightly.yml
git commit -m "build: add nightly DCMTK interop and scale runs"
```

### Task 4: 文档与首次运行

**Files:**
- Modify: `AGENTS.md`（Build and Run 或 Testing 一节加一行 CI 说明）

- [ ] **Step 1: AGENTS.md 说明 CI**：推送时运行 `ci.yml`，每晚运行 `nightly.yml`，zip 在 Actions 构建产物 `zips` 中保留 7 天。
- [ ] **Step 2: Commit**：`docs: describe the CI workflows`
- [ ] **Step 3: 推送分支触发 CI（需用户同意推送到公开仓库）**

Run: `git push -u origin <branch>`，然后 `gh run watch`。
Expected: verify 3 项、package、smoke 5 项全部成功；失败按 systematic-debugging 定位修复后重推。手动触发一次 nightly：`gh workflow run nightly.yml --ref <branch>`（workflow_dispatch 需要文件已在默认分支，否则合并后再触发）。
