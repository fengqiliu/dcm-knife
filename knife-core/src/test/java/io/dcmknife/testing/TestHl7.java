package io.dcmknife.testing;

import java.nio.charset.Charset;

/** 合成的 HL7 v2 测试消息，不含真实患者数据。 */
public final class TestHl7 {
  public static final Charset GB18030 = Charset.forName("GB18030");
  public static final String PATIENT_ID = "P1001";

  private TestHl7() {}

  /** ORM^O01 申请消息，段以 CR 分隔，末尾一个 CR。只有 PID-5 可能含非 ASCII 字符。 */
  public static String order(String controlId, String charset, String patientName) {
    return "MSH|^~\\&|HIS|H1|RIS|R1|20261221100000||ORM^O01|" + controlId + "|P|2.4||||||" + charset + "\r"
        + "PID|1||" + PATIENT_ID + "||" + patientName + "||19800101|M\r"
        + "ORC|NW|O1\r"
        + "OBR|1|O1||CT001^CHEST CT\r"
        + "ZDS|1.2.3.4^100^Application^DICOM\r";
  }

  /** 每个参数对应一个 GBK 第二字节等于它的汉字，用来检查是否把汉字拆坏。 */
  public static String gbkCharsEndingIn(int... secondBytes) {
    Charset gbk = Charset.forName("GBK");
    var sb = new StringBuilder();
    for (int second : secondBytes) {
      int before = sb.length();
      for (char c = 0x4E00; c <= 0x9FFF && sb.length() == before; c++) {
        byte[] b = String.valueOf(c).getBytes(gbk);
        if (b.length == 2 && (b[1] & 0xFF) == second) {
          sb.append(c);
        }
      }
      if (sb.length() == before) {
        throw new IllegalArgumentException("没有第二字节为 " + second + " 的汉字");
      }
    }
    return sb.toString();
  }
}
