package io.dcmknife.core.result;

/**
 * 稳定的英文警告码。后续任务只追加值，已有值不允许改名。
 */
public enum WarningCodes {
  HOME_FALLBACK("便携目录不可写，已改用用户主目录", "检查 --home 指定目录的路径和写入权限"),
  CHARSET_MISMATCH("字符集声明与内容不一致或未声明", "查看各候选编码的解码结果，确认后用 charset fix 修复"),
  MAPPING_CONTAINS_PHI("映射表含原始患者信息，请妥善保管，不要随脱敏数据一起外发", null),
  FIREWALL_MAY_BLOCK("Windows 防火墙已开启，且没有找到放行该端口的入站规则，对方可能连不上本机", null),
  TLS_INSECURE("已跳过 TLS 证书校验，无法确认对方身份", "排查完成后把医院 CA 放入 config/tls/ca/，并去掉 --tls-insecure 或节点的 insecure 设置"),
  HL7_CHARSET("消息含中文等非 ASCII 字符，但 MSH-18 没有声明编码或声明与内容不符，对方可能显示乱码",
      "用 dcmknife hl7 dump 查看编码诊断"),
  HL7_INCOMPLETE_MESSAGE("收到了内容，但一直没有收完一条 HL7 消息", "请对方核对 MLLP 封包：0x0B 开始，0x1C 0x0D 结束");

  private final String message;
  private final String hint;

  WarningCodes(String message, String hint) {
    this.message = message;
    this.hint = hint;
  }

  public String message() {
    return message;
  }

  public String hint() {
    return hint;
  }

  /** 生成警告，{@code detail} 不为空时拼在 message 后面。 */
  public KnifeWarning toWarning(String detail) {
    return new KnifeWarning(name(), Messages.join(message, detail), hint);
  }
}
