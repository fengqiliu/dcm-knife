# dcm-knife 二期界面开发

依据 [二期设计](../specs/2026-12-11-dcm-knife-design.md#53-界面)。保持 CLI 与 Web 共用 `knife-core`。

## 首批交付

- `dcmknife ui` 通过同一 JVM 内的 Javalin 提供本机 HTTP 服务。默认尝试打开浏览器应用窗口，使用 `--no-open` 时输出地址供手动访问。
- Vue 节点页支持查找、添加、编辑、删除、标记生产节点和执行 C-ECHO。CLI 和 Web 使用相同的 `config/nodes.json` 与 `logs/diagnosis/`。编辑时以节点名为配置键。
- HTTP 仅监听 IPv4 回环地址。API 检查请求的 Host 和 Origin，改变状态的请求须带同源界面使用的请求头。
- Java 构建通过 npm 的锁文件安装依赖，由 Vite 构建前端并将静态资源打入 `knife-server`。构建机需要 JDK 21、Maven 3.9+ 和 Node.js 22.12+（也支持 Node.js 24）。解压运行只使用包内运行时。

## 首批验证

- `mvn -B -ntp -Pdist verify` 通过 372 项测试。新增集成测试覆盖节点增删改查、CLI 与 HTTP 配置共享、跨域请求拒绝、C-ECHO 和诊断落盘。
- Windows x64 和无外网的 Linux x64 容器均通过最终 ZIP 的 SHA-256、HTTP 页面及静态资源、共享节点读取和真实回环 C-ECHO 检查，状态为 `0x0000`。
- 浏览器控制服务不可用，页面视觉、点击交互和自动打开浏览器仍待直接验证。

## 第二批交付

- 文件检查页：浏览后端机器的文件，搜索和修改 tag，首帧缩略图，字符集诊断与修复。修改默认写到 `dcmknife-out`，原地修改保留 `.bak`。详见 [实施计划](2026-12-12-dcm-knife-phase2-files.md)。

## 第三批交付

- 发送页和批处理页（批量修改、脱敏、字符集修复）：任务在后台运行，界面轮询进度快照，可停止；停止的发送任务可以继续。向生产节点发送须输入节点名确认。详见 [实施计划](2026-12-12-dcm-knife-phase2-send-batch.md)。

## 后续交付

- Storage 和 MWL 模拟服务、日志历史和导出。
- 带口令的远程模式和文件上传下载。

查询与获取页面、QR SCP 及测试数据生成按批准的分期安排实施。
