# 第三阶段：查询与获取

基于 [总体设计](../specs/2026-12-11-dcm-knife-design.md) 和二期基线 `57f0309`。

## Task 1 · C-FIND 分层查询

- `#/query` 选择已保存节点，支持 Patient Root 和 Study Root。按患者、检查、序列、影像分层查询。前端保留上级查询快照、页码及勾选，切换节点或模型后清空上下文。
- `POST /api/query/find` 使用现有 UI 会话与同源检查。请求字段为 `node`、`model`、`level`、`keys`、`maxResults`。查询条件放在 JSON 请求体中，不写入 URL。复用核心 FindService、超时设置与诊断存储。
- 服务端校验查询模型、层级、匹配字段及必需的上级标识。参数错误返回 400，节点不存在返回 404。DICOM 失败保留 FindResult 的 error、finalStatus 和 report，界面区分无匹配与失败。
- 每次最多 1000 条，达到上限请求 C-CANCEL。分页在本次结果内进行，每页 20 条。完整参数及操作示例见现场使用说明 §2.2.7。

### Task 1 验证记录

- `mvn -o -B -ntp verify` 共 436 项，435 通过，Windows 缺少符号链接权限跳过 1 项。
- QueryApiTest 使用回环 C-FIND 测试端检查四级请求、中文姓名、日期范围、结果截断、空结果、失败状态和非法参数。RemoteUiTest 检查未登录访问被拒绝。
- Edge 配合回环测试端从患者查询到检查第 2 页，再查序列和影像，核对实例 UID、返回后的选择、诊断详情、空结果、失败及截断提示。未进行真实 PACS 或第三方互操作验收。

## Task 2 · C-MOVE 获取与目标 AE

- C-FIND 成功且有记录时附带 `queryId`。服务端最多保留最近 32 份查询的检索键，30 分钟后不可使用。仅按原查询层级、模型和源节点发起获取，拒绝缺失、冲突、重复标识和已改变的源配置。
- `POST /api/query/move` 接收 `queryId`、从 0 开始的行号数组 `rows`、`destinationAet` 和生产节点名数组 `confirmations`，校验整批后返回 HTTP 202 任务快照。支持 Patient Root 四级和 Study Root 三级。原有 CLI 的 Study Root 行为保持不变。
- 每批最多 50 条，按勾选顺序逐项发起。相同查询同时只允许一个获取任务。复用任务列表、协作停止和诊断报告，已完成的批次保留逐项响应。未知目标 AE 停止后续请求，关联内控制见 Task 4。
- 现场操作与实际路由边界见现场使用说明 §2.2.8。

### Task 2 验证记录

- `mvn -o -B -ntp verify` 共 440 项，439 通过，FileBrowserTest 的 Windows 符号链接用例跳过 1 项。

- RetrieveApiTest（原 MoveApiTest）用本机模拟 PACS 和独立 Storage 接收端验证四级检索键、跨行选择、生产确认、无效选择、节点变更、未知目标及落盘实例 UID。模拟 PACS 使用固定合成影像集，检索键通过抓取收到的请求核对，未验证厂商数据库匹配行为。
- 无头 Edge 从患者下钻到影像，验证源与目标生产确认、成功状态、接收端落盘、诊断详情及手动输入未知 AE 后的 0xA801。未进行跨机器或现场 PACS 验收。

## Task 3 · C-GET 同关联收图

- RetrieveApi 和 RetrievePanel 统一处理两种获取方式。GET `/api/query/get-defaults` 返回服务端默认路径。POST `/api/query/get` 接收 queryId、rows、outputDir 及可选 extraSopClasses，返回 HTTP 202 任务快照。沿用源节点及检索键校验，同一查询的两种获取互斥。
- 保留 CLI 默认 Study Root 获取。界面另支持 Patient Root 四级获取，共用 Storage SCP 角色协商、文件写入与重复检测。远程模式沿用共享目录限制。结果统计实际接收和重复数，recent 保留最近 200 个文件事件，界面每页显示 10 条。跳转检查时仅在页面内存中传递文件路径。
- 详见现场使用说明 §2.2.9。关联内取消及重试见 Task 4。

### Task 3 验证记录

- `mvn -o -B -ntp verify` 共 442 项，441 通过，FileBrowserTest 因 Windows 符号链接权限跳过 1 项。RetrieveApiTest 验证 Patient Root 四级、Study Root、附加 SOP 类、远程认证、目录限制、重复替换和实际文件 UID，保留 C-MOVE 回归。
- 无头 Edge 从患者下钻到影像，打开目录选择器，连续两次 C-GET 同一合成 CT，核对 0x0000、重复标记和单一落盘文件，跳转文件检查后验证选中文件及缩略图。只验证了本机回环环境。

## Task 4 · 获取进度、主动取消和重试

- 任务详情增加 transfer，独立统计当前 Pending 子操作、整批已返回计数、实际收图、重复数、耗时和未执行行号。CLI 仍使用原有默认行为。
- 停止信号向当前 DIMSE 请求发送一次 C-CANCEL。最终响应决定记录状态，保留已收文件、失败 UID 和本地写入失败明细。
- POST `/api/query/retry` 只接收 taskId 和可选 confirmations。服务端根据原任务选择失败、已取消及未执行的行号，重新检查查询快照、节点、生产确认和目录权限。重试按整条记录执行，不做实例级去重。详见现场使用说明 §2.2.10。

### Task 4 验证记录

- `mvn -o -B -ntp verify` 共 448 项，447 通过，Windows 符号链接权限限制跳过 1 项。首次部分失败测试误把未协商存储类的返回值设为 0xB000，已按测试端实际失败路径拆成 0xA702 和 0xB000 两种用例。
- 回环 C-MOVE 与 C-GET 测试均在第 2 条记录传输期间停止，重复停止只产生一次 C-CANCEL。测试端返回 0xFE00，重试请求只含第 2、3 条，C-MOVE 重新检查生产确认。另验证失败实例 UID、已收文件、重复提交、对端中断及 500 ms 的测试超时。
- Edge 回环验证 C-GET 的双层进度、取消响应与 2/3 条记录重试。测试端对每次请求返回同一组合成实例，记录级重试范围通过请求键核对，收图速率仅用于功能检查。未实测厂商 PACS 取消行为。
