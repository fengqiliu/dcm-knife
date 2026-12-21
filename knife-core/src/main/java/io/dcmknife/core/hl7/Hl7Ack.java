package io.dcmknife.core.hl7;

import io.dcmknife.core.charset.CharsetCandidates;
import io.dcmknife.core.result.KnifeException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicLong;

/** 生成应答消息。除来信中的应用名、机构名和控制 ID 按原字节带回外，内容只用 ASCII。 */
final class Hl7Ack {
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
  private static final AtomicLong SEQUENCE = new AtomicLong();

  private Hl7Ack() {}

  /**
   * @param received 收到的内容；不是 HL7 时用默认分隔符，不带 MSA-2
   * @param code MSA-1
   * @param fallbackApp 来信没写接收应用时使用的本机应用名
   */
  static byte[] build(byte[] received, String code, String fallbackApp) {
    Hl7Message m;
    try {
      m = Hl7Inspector.inspect(Hl7Files.split(received).getFirst());
    } catch (KnifeException e) {
      m = null;
    }
    String time = TIME.format(LocalDateTime.now());
    String s = value(m, 1, "|");
    String header = String.join(s, "MSH", value(m, 2, "^~\\&"), value(m, 5, fallbackApp), value(m, 6, ""),
        value(m, 3, ""), value(m, 4, ""), time, "", "ACK", "DK" + time + SEQUENCE.incrementAndGet(),
        value(m, 11, "P"), value(m, 12, "2.4"));
    String msa = String.join(s, "MSA", code, value(m, 10, ""));
    String used = m == null ? CharsetCandidates.UTF8 : m.charset().used();
    return (header + "\r" + msa + "\r").getBytes(Hl7Charset.charset(used));
  }

  private static String value(Hl7Message m, int field, String fallback) {
    return m == null ? fallback : m.value("MSH-" + field).orElse(fallback);
  }
}
