package io.dcmknife.core.hl7;

import java.util.Map;
import java.util.Set;

/** MSA-1 应答代码的含义（HL7 表 0008）。 */
final class AckCodes {
  private static final Set<String> ACCEPTED = Set.of("AA", "CA");
  private static final Map<String, String> MESSAGES = Map.of(
      "AA", "已接受并处理",
      "AE", "对方处理出错",
      "AR", "对方拒收：消息类型、版本或处理 ID 不符，或系统忙",
      "CA", "已接收，处理结果另行通知",
      "CE", "对方接收出错",
      "CR", "对方拒绝接收");

  private AckCodes() {}

  static boolean known(String code) {
    return MESSAGES.containsKey(code);
  }

  static boolean accepted(String code) {
    return ACCEPTED.contains(code);
  }

  static String messageZh(String code) {
    return MESSAGES.getOrDefault(code, "不认识的应答代码");
  }
}
