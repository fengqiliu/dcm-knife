package io.dcmknife.core.hl7;

import io.dcmknife.core.charset.CharsetCandidates;
import io.dcmknife.core.charset.CharsetReport.Verdict;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * MSH-18 的声明与实际字节的对照结果。编码名与 DICOM 字符集诊断相同（见 {@link CharsetCandidates}）。
 *
 * @param declared MSH-18 的原文，未声明时为 null
 * @param suggested 建议的编码，无需判断或无法判断时为 null
 * @param used 拆分和显示字段所用的编码
 * @param fields 含非 ASCII 字符的字段
 */
public record Hl7Charset(String declared, Verdict verdict, String suggested, String used, List<TextField> fields,
    String messageZh) {

  /** 含非 ASCII 字符的字段，按每种候选编码解码的结果（{@code rawHex} 最多前 64 字节）。 */
  public record TextField(String hl7Path, String rawHex, Map<String, String> decodings, List<String> validIn) {}

  /** HL7 消息的候选编码，按建议的优先顺序。 */
  static final List<String> CANDIDATES = List.of(CharsetCandidates.UTF8, CharsetCandidates.GB18030,
      CharsetCandidates.GBK, CharsetCandidates.LATIN1);

  /** 键已去掉空格、连字符和下划线。 */
  private static final Map<String, String> DECLARATIONS = Map.of(
      "UNICODEUTF8", CharsetCandidates.UTF8, "UTF8", CharsetCandidates.UTF8,
      "GB180302000", CharsetCandidates.GB18030, "GB180302005", CharsetCandidates.GB18030,
      "GB180302022", CharsetCandidates.GB18030, "GB18030", CharsetCandidates.GB18030,
      "GBK", CharsetCandidates.GBK, "GB2312", CharsetCandidates.GBK,
      "8859/1", CharsetCandidates.LATIN1, "ISO88591", CharsetCandidates.LATIN1);
  /** HL7 表 0211 中其他可能出现的编码名。 */
  private static final Pattern OTHER_NAMES = Pattern.compile(
      "ASCII|8859/\\d{1,2}|ISOIR\\d{1,3}|UNICODE|UNICODEUTF(16|32)|BIG5|CNS116431992|KSX1001|JISX02\\d\\d(1990)?");

  private static String key(String declared) {
    return declared.replaceAll("[ _-]", "").toUpperCase(Locale.ROOT);
  }

  /** 声明对应的候选编码；ASCII 和不认识的声明返回 null。 */
  static String codeOf(String declared) {
    return DECLARATIONS.get(key(declared));
  }

  /** 是否是编码名。不是时可能是错位的其他字段内容，不应出现在说明文字和遮蔽后的结果中。 */
  public static boolean recognized(String declared) {
    return codeOf(declared) != null || OTHER_NAMES.matcher(key(declared)).matches();
  }

  static Charset charset(String code) {
    return switch (code) {
      case CharsetCandidates.UTF8 -> StandardCharsets.UTF_8;
      case CharsetCandidates.GB18030 -> Charset.forName("GB18030");
      case CharsetCandidates.GBK -> Charset.forName("GBK");
      default -> StandardCharsets.ISO_8859_1;
    };
  }

  /** 说明文字中的编码名：HL7 接口不使用 DICOM 的 ISO_IR 写法。 */
  static String displayName(String code) {
    return switch (code) {
      case CharsetCandidates.UTF8 -> "UTF-8";
      case CharsetCandidates.LATIN1 -> "Latin-1";
      default -> code;
    };
  }

  /** 按内容判断编码；全是 ASCII 或没有候选能完整解码时返回 null。 */
  static String detect(byte[] raw) {
    if (!hasNonAscii(raw)) {
      return null;
    }
    if (truncatedUtf8(raw, 2, 3)) {
      return CharsetCandidates.UTF8;
    }
    // 少数汉字的 GBK 字节恰好也是合法的双字节 UTF-8（多为西里尔、阿拉伯字母），所以先看哪种编码解出汉字
    for (String code : List.of(CharsetCandidates.UTF8, CharsetCandidates.GB18030)) {
      if (decodesToChinese(code, raw)) {
        return code;
      }
    }
    return CANDIDATES.stream().filter(c -> CharsetCandidates.strictlyValid(c, raw)).findFirst().orElse(null);
  }

  /**
   * 内容是 UTF-8 中文，只是个别字符不完整（多为按字节数截断字段）。严格解码会失败，剩下的半个字符又常与后面的分隔符
   * 凑成合法的 GB18030，容易误判。完整的汉字须不少于 {@code minimum} 个，且不少于残缺处的 {@code ratio} 倍。
   */
  static boolean truncatedUtf8(byte[] raw, int minimum, int ratio) {
    int complete = 0;
    int broken = 0;
    for (int i = 0; i < raw.length; ) {
      int b = raw[i] & 0xFF;
      int length = b < 0x80 ? 1 : b >= 0xC2 && b <= 0xDF ? 2 : b >= 0xE0 && b <= 0xEF ? 3 : b >= 0xF0 && b <= 0xF4 ? 4 : 0;
      int end = i + 1;
      while (end < i + length && end < raw.length && (raw[end] & 0xC0) == 0x80) {
        end++;
      }
      if (length == 0 || end < i + length) {
        broken++;
      } else if (length == 3) {
        int cp = (b & 0x0F) << 12 | (raw[i + 1] & 0x3F) << 6 | raw[i + 2] & 0x3F;
        complete += cp >= 0x4E00 && cp <= 0x9FFF ? 1 : 0;
      }
      i = end;
    }
    return broken > 0 && complete >= minimum && complete >= broken * ratio;
  }

  /** 声明可用于这段字节，但内容明显是另一种编码时返回后者，否则返回 null。 */
  static String contradiction(String declaredCode, byte[] raw) {
    if (!declaredCode.equals(CharsetCandidates.UTF8) && decodesToChinese(CharsetCandidates.UTF8, raw)) {
      return CharsetCandidates.UTF8;
    }
    if (declaredCode.equals(CharsetCandidates.LATIN1) && highBytesArePaired(raw)
        && decodesToChinese(CharsetCandidates.GB18030, raw)) {
      return CharsetCandidates.GB18030;
    }
    return null;
  }

  static boolean hasNonAscii(byte[] raw) {
    for (byte b : raw) {
      if (b < 0) {
        return true;
      }
    }
    return false;
  }

  private static boolean decodesToChinese(String code, byte[] raw) {
    return CharsetCandidates.strictlyValid(code, raw)
        && new String(raw, charset(code)).codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF);
  }

  /** 连续的非 ASCII 字节都成对出现：中文通常如此，西欧文字中的重音字母多为单个。 */
  private static boolean highBytesArePaired(byte[] raw) {
    int run = 0;
    for (byte b : raw) {
      if (b < 0) {
        run++;
      } else if (run % 2 != 0) {
        return false;
      }
    }
    return run % 2 == 0;
  }
}
