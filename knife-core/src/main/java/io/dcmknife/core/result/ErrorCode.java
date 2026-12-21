package io.dcmknife.core.result;

/**
 * 稳定的英文错误码及其退出码。后续任务只追加值，已有值不允许改名。
 *
 * <p>退出码：1 DICOM 层失败；2 参数或环境错误；3 需要确认但未提供。
 */
public enum ErrorCode {
  INVALID_ARGUMENT(2, "参数错误", "运行 dcmknife <命令> --help 查看用法"),
  FILE_NOT_FOUND(2, "文件或目录不存在", "检查路径是否正确，含空格的路径要加引号"),
  NODE_NOT_FOUND(2, "节点不存在", "运行 dcmknife node list 查看已保存的节点"),
  JOB_NOT_FOUND(2, "找不到该发送任务", "检查任务号；任务记录在 便携目录/data/jobs 下"),
  NODE_EXISTS(2, "节点已存在", "使用其他节点名，或加 --force 覆盖节点配置"),
  PORT_IN_USE(2, "端口已被占用", "换一个端口（--port），或关闭占用该端口的程序；可用 netstat -ano | findstr :<端口> 查看占用进程"),
  IO_ERROR(2, "读写文件失败", "检查磁盘空间和目录权限"),
  INTERNAL_ERROR(2, "内部错误", "加 --verbose 重新运行，并把日志反馈给开发者"),
  NOT_DICOM(1, "不是 DICOM 文件", "确认文件来源，或检查文件是否完整"),
  PARTIAL_FAILURE(1, "部分文件处理失败", "查看每个文件的错误信息，处理后重新运行"),
  SKIPPED_DICOMDIR(1, "DICOMDIR 是目录索引文件，已跳过", "DICOMDIR 不是影像，不需要处理"),
  CONNECTION_REFUSED(1, "连接被拒绝：对方端口没有在监听", "核对对方 IP 和端口；确认 PACS 服务已启动、防火墙已放行该端口"),
  UNKNOWN_HOST(1, "无法解析主机名", "检查主机名拼写，或直接使用 IP 地址"),
  HOST_UNREACHABLE(1, "主机不可达：网络没有通往对方的路由", "检查网线、VLAN、网关和防火墙，先用 ping 确认网络连通"),
  CONNECT_TIMEOUT(1, "建立 TCP 连接超时", "检查 IP 是否正确、防火墙是否丢弃了连接；可用 --connect-timeout 加大超时"),
  ASSOCIATE_TIMEOUT(1, "TCP 已连通，但对方没有回应关联请求", "确认端口确实是 DICOM 服务，而不是 HTTP 或其他服务；可用 --accept-timeout 加大超时"),
  RESPONSE_TIMEOUT(1, "关联已建立，但等待对方响应超时", "对方处理较慢或卡住；可用 --response-timeout 加大超时，并查看对方日志"),
  PEER_CLOSED(1, "对方主动断开了连接", "查看对方日志；常见原因是对方不接受本机 IP 或 AE Title，或进程异常"),
  ASSOC_REJECTED_CALLING_AE(1, "关联被拒：对方不认识本机的 AE Title（Calling AE）", "请在对方 PACS 中添加本机的 AE Title、IP 和端口，注意大小写和空格"),
  ASSOC_REJECTED_CALLED_AE(1, "关联被拒：对方的 AE Title（Called AE）不对", "请核对对方 PACS 中配置的 AE Title，注意大小写和空格"),
  ASSOC_REJECTED_APP_CONTEXT(1, "关联被拒：不支持的应用上下文", "对方实现不标准，请联系对方厂商确认 DICOM 应用上下文"),
  ASSOC_REJECTED_PROTOCOL_VERSION(1, "关联被拒：协议版本不受支持", "对方实现不标准，请联系对方厂商"),
  ASSOC_REJECTED_CONGESTION(1, "关联被拒：对方暂时繁忙", "稍后重试，或减少并发连接数"),
  ASSOC_REJECTED_LOCAL_LIMIT(1, "关联被拒：对方连接数已达上限", "稍后重试，或请对方调大最大连接数"),
  ASSOC_REJECTED_NO_REASON(1, "关联被拒：对方没有给出原因", "查看对方日志；常见原因是 AE Title、IP 白名单配置不对"),
  ASSOC_ABORTED(1, "关联被中止（A-ABORT）", "查看对方日志确认中止原因；需要原始字节时请用 Wireshark 抓包"),
  NO_ACCEPTED_PRESENTATION_CONTEXT(1, "对方没有接受任何表示上下文", "对方不支持该 SOP 类或传输语法；查看诊断报告中的 PC 对照表，请对方开通对应的 SOP 类"),
  DIMSE_FAILURE(1, "DICOM 操作失败", "查看状态码说明和对方日志"),
  CONFIRMATION_REQUIRED(3, "该操作需要确认", "按提示加上确认参数后重新运行"),
  PRODUCTION_CONFIRMATION_MISMATCH(
      3, "目标是生产节点，确认参数与节点名不一致", "加上 --confirm-production <节点名>，节点名必须与目标一致"),
  NO_PIXEL_DATA(1, "文件没有像素数据", "这类文件（如结构化报告、KOS）本身不含图像"),
  PREVIEW_UNSUPPORTED(1, "此平台不支持该压缩格式预览", "不影响查看 tag、修改和发送；需要预览时可先用其他工具解压缩"),
  STOPPED(1, "已按要求停止", "发送任务可用任务号继续；批处理可对未处理的文件重新运行"),
  JOB_BUSY(2, "该发送任务正在继续发送中", "等它结束，或先停止正在运行的那个任务"),
  TASK_NOT_FOUND(2, "任务不存在", "任务只保存在本次界面运行期间，请刷新任务列表"),
  TOO_MANY_FILES_FOR_JSON(2, "文件太多，不适合一次输出为 JSON", "改用 --format jsonl 逐行输出"),
  COMMIT_REPORT_TIMEOUT(1, "等待存储承诺回报超时，承诺结果未知", "确认 PACS 在原关联回报，或增大 --report-timeout"),
  INVALID_COMMIT_REPORT(1, "存储承诺回报无效，承诺结果未知", "按 Transaction UID 核对 PACS 的回报和请求清单"),
  COMMIT_FAILED(1, "PACS 未承诺全部实例", "查看失败实例和原因码，核查 PACS 归档记录"),
  TLS_UNTRUSTED_CERTIFICATE(1, "对方的 TLS 证书不受信任或已过期",
      "把签发该证书的医院 CA 放入 便携目录/config/tls/ca/（PEM 或 DER）；排查时可临时加 --tls-insecure"),
  TLS_CLIENT_CERT_REQUIRED(1, "对方要求客户端证书，本机没有提供或对方不认可",
      "把本机证书和私钥放到 便携目录/config/tls/client.p12，密码用环境变量 DCMKNIFE_TLS_PASSWORD 提供，并请对方信任该证书"),
  TLS_HANDSHAKE_FAILED(1, "TLS 握手失败",
      "确认对方端口开启了 DICOM TLS 并支持 TLS 1.2 或 1.3；对方是明文端口时不要用 TLS"),
  CODEC_UNAVAILABLE(2, "本机没有可用的 JPEG XL 编解码库", "请从发行包的启动脚本运行，并检查 lib/native/ 下的 OpenCV 库是否完整"),
  ALREADY_JPEG_XL(1, "文件已是 JPEG XL 格式，已跳过", "不需要再次压缩"),
  SOURCE_NOT_LOSSLESS(1, "源文件可能是有损压缩，已跳过", "请使用未压缩或无损压缩的原始文件"),
  PIXEL_FORMAT_UNSUPPORTED(1, "不支持无损压缩这种像素格式", "目前支持 8 或 16 位的灰度图和 RGB 彩色图"),
  PIXEL_VERIFY_FAILED(1, "压缩后还原的像素与原图不一致，没有写出文件", "请保留原始文件，并把该文件的像素参数反馈给开发者"),
  SOURCE_SYNTAX_UNSUPPORTED(1, "无法解码源文件的传输语法", "请先用其他工具解压为未压缩格式，再重新运行"),
  TRANSCODE_FAILED(1, "无法压缩或核对该文件", "检查磁盘空间和文件是否完整；都正常时，可能是编解码库不支持该图像的尺寸或格式"),
  NOT_HL7(1, "不是 HL7 v2 消息", "确认文件以 MSH 段开头；暂不支持 XML 格式的 HL7"),
  HL7_ACK_TIMEOUT(1, "消息已发出，但没有收到应答，对方是否处理未知",
      "先在对方系统核对是否已收到，不要直接重发；可用 --response-timeout 加大超时"),
  HL7_INVALID_ACK(1, "对方的应答无效，处理结果未知", "核对对方接口的应答格式，并在对方系统确认消息是否已处理"),
  HL7_REJECTED(1, "对方拒绝了消息", "查看应答中的 MSA、ERR 段和对方接口日志");

  private final int exitCode;
  private final String message;
  private final String hint;

  ErrorCode(int exitCode, String message, String hint) {
    this.exitCode = exitCode;
    this.message = message;
    this.hint = hint;
  }

  public int exitCode() {
    return exitCode;
  }

  public String message() {
    return message;
  }

  public String hint() {
    return hint;
  }

  /** 生成错误，{@code detail} 不为空时拼在 message 后面。 */
  public KnifeError toError(String detail) {
    return new KnifeError(name(), Messages.join(message, detail), hint);
  }
}
