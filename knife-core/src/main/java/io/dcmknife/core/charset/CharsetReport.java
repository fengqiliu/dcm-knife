package io.dcmknife.core.charset;

import java.util.List;
import java.util.Map;

/**
 * 字符集诊断结果。
 *
 * @param declared (0008,0005) 的声明值，未声明时为空列表
 * @param suggested 建议使用的编码（标准名），无法判断或无需判断时为 null
 * @param fields 含非 ASCII 字节的文本字段
 */
public record CharsetReport(
    List<String> declared, Verdict verdict, String suggested, List<Field> fields, String messageZh) {

  public enum Verdict {
    /** 声明与内容一致。 */
    OK,
    /** 文本字段全是 ASCII。 */
    NO_NON_ASCII,
    /** 含非 ASCII 字节，但没有声明字符集。 */
    UNDECLARED_NON_ASCII,
    /** 声明与实际字节疑似不一致。 */
    MISMATCH_SUSPECTED
  }

  /**
   * 一个含非 ASCII 字节的字段。
   *
   * @param tag 路径，如 {@code (0010,0010)}，序列中的字段为 {@code (0040,0275)[0].(0032,1060)}
   * @param keyword 同样形式的关键字路径；私有或未知 tag 用十六进制
   * @param rawHex 原始字节的十六进制（最多前 64 字节）
   * @param decodings 按 {@link CharsetCandidates#ORDER} 中每种编码解码的结果
   * @param validIn 能严格解码这段字节的编码
   */
  public record Field(
      String tag, String keyword, String vr, String rawHex, Map<String, String> decodings,
      List<String> validIn) {}
}
