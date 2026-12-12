# dcm-knife 二期发行包验收记录

2026-12-12 · 0.1.0-SNAPSHOT · Windows x64 / Linux x64

## 结论与范围

两个平台的最终 ZIP 均通过包内运行时回环验收。Windows 另用 Edge 检查六页导航和诊断下载。测试使用合成影像、隔离目录和同机连接，未进行医院现场 UAT 或生产安全验收。

构建基于 `master` 的 `0fd5a82` 及工作区第六、七批未提交变更，单独检出该提交无法重现本次产物。Maven 3.9.12、构建 JDK 21.0.8，两个包内运行时均为 21.0.13.1。首轮 PowerShell 将测试标准错误输出当成终止错误。以下结果来自分离 stdout、stderr 后重新执行的 `mvn -o -B -ntp -Pdist verify`，进程退出码 0，耗时 2 分 06 秒。测试期间有一次 C-STORE 响应 A-ABORT 警告，未导致测试失败。

| 测试 | 总数 | 通过 | 跳过 |
|---|---:|---:|---:|
| core 单元 | 208 | 207 | 1 |
| core 集成 | 49 | 49 | 0 |
| server | 36 | 36 | 0 |
| cli | 140 | 140 | 0 |
| 合计 | 433 | 432 | 1 |

Windows 缺少创建符号链接权限，FileBrowserTest 跳过一项。未启用 scale、interop，未进行独立机器间联调、远程超时等待、传输上限压测或真实 PACS/RIS 互操作验收。

## 交付校验

| 文件 | 字节 | SHA-256 |
|---|---:|---|
| dcmknife-0.1.0-SNAPSHOT-win-x64.zip | 48187515 | `c6fde161025935b279cbe623b0d080c9d37566d8d8fefe4843b906641a736175` |
| dcmknife-0.1.0-SNAPSHOT-linux-x64.zip | 51689339 | `5fe5a38b1f13d40a2b9b5f8889ec7888dee00e7f9158422b6923d7867155f018` |

## 实测路径

- 两个 ZIP 都检查 SHA-256、ZIP CRC、中文带空格目录、版本、HTTP 首页与六页路由。Windows 使用 smoke.cmd 验证启动器，扩展脚本直接调用包内 java.exe。Linux 在禁用外网的 python:3.13-slim x86_64 容器中运行包内启动器。两个原有脚本均输出 SMOKE OK。Linux 镜像缺少 unzip，原 smoke.sh 使用 Python zipfile 适配器解压并恢复执行位。
- 两端均以随机口令启用远程 UI，在回环地址验证未登录拒绝、登录、共享目录外访问拒绝和注销。上传一份合成 CT，检查原始 SOP Instance UID、首帧 PNG、批量修改后的患者 ID 和原文件未变，另验证脱敏输出。启动 Storage 后执行 C-ECHO、C-STORE，检查接收文件的相同 UID 与修改后的患者 ID。单文件和 ZIP 内各文件逐字节比对通过。
- 两端均启动 MWL，先后查询到 QA001、QA002，期间只保存工作列表，不重启服务。读取发起、接收两个方向的关联详情并验证表示上下文。
- Windows 最终包通过无头 Edge 逐页导航、AE 与方向筛选、PC 结果、摘要与完整 JSON 下载内容核对以及 A700 解释。Linux 未做桌面浏览器操作。
- 首轮 Windows 系统临时目录无法创建远程共享目录，深层输出目录又出现 Python 枚举和清理失败。最终脚本改用包所在可写目录和较短的独立共享目录。现场请选可写短路径，超长路径支持仍待验证。

## 复测

使用可信的原名 ZIP 和同目录的 `.zip.sha256`，在相应平台运行。扩展脚本使用 Python 3.11+ 标准库，会短时在所有 IPv4 接口监听随机端口，仅在隔离测试环境使用。Windows 要求 ZIP 所在目录可写。临时口令和数据仅用于本次测试。

```powershell
knife-dist\scripts\smoke.cmd knife-dist\target\dcmknife-0.1.0-SNAPSHOT-win-x64.zip
python knife-dist/scripts/phase2-smoke.py knife-dist/target/dcmknife-0.1.0-SNAPSHOT-win-x64.zip
```

```sh
sh knife-dist/scripts/smoke.sh knife-dist/target/dcmknife-0.1.0-SNAPSHOT-linux-x64.zip
python3 knife-dist/scripts/phase2-smoke.py knife-dist/target/dcmknife-0.1.0-SNAPSHOT-linux-x64.zip
```
