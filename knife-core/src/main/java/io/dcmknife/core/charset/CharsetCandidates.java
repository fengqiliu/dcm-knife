package io.dcmknife.core.charset;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.dcm4che3.data.SpecificCharacterSet;

/** 中文现场常见的候选字符集，以及严格解码判断。 */
public final class CharsetCandidates {
  public static final String IR58 = "ISO 2022 IR 58";
  public static final String UTF8 = "ISO_IR 192";
  public static final String GB18030 = "GB18030";
  public static final String GBK = "GBK";
  public static final String LATIN1 = "ISO_IR 100";

  /** 建议编码时的优先顺序。 */
  public static final List<String> ORDER = List.of(IR58, UTF8, GB18030, GBK, LATIN1);

  /** 多值分隔符；ISO 2022 解码在这里复位到默认字符集。 */
  private static final String VALUE_DELIMITER = "\\";
  private static final byte ESC = 0x1B;
  private static final byte[] IR58_DESIGNATION = {0x1B, 0x24, 0x29, 0x41};

  private static final Map<String, String> ALIASES = Map.of(
      "utf8", UTF8,
      "utf-8", UTF8,
      "gb18030", GB18030,
      "gbk", GBK,
      "ir58", IR58,
      "latin1", LATIN1,
      "iso-8859-1", LATIN1);

  private CharsetCandidates() {}

  /** 编码名对应的 (0008,0005) 取值。 */
  public static String[] dicomValue(String code) {
    return IR58.equals(code) ? new String[] {"", IR58} : new String[] {code};
  }

  /** 把别名（不区分大小写）转成标准编码名；无法识别时报 {@code INVALID_ARGUMENT}。 */
  public static String normalize(String alias) {
    if (alias == null || alias.isBlank()) {
      throw unknown(alias);
    }
    String trimmed = alias.strip();
    for (String code : ORDER) {
      if (code.equalsIgnoreCase(trimmed)) {
        return code;
      }
    }
    String mapped = ALIASES.get(trimmed.toLowerCase(Locale.ROOT));
    if (mapped == null) {
      throw unknown(alias);
    }
    return mapped;
  }

  /**
   * 这段字节能否被该编码严格解码。ISO 2022 以外的编码中出现 ESC（0x1B）一律视为无效：只有代码扩展才会用到转义序列。
   */
  public static boolean strictlyValid(String code, byte[] raw) {
    if (IR58.equals(code)) {
      return indexOf(raw, IR58_DESIGNATION) >= 0 && !decodeIr58(raw).contains("\uFFFD");
    }
    if (contains(raw, ESC)) {
      return false;
    }
    if (LATIN1.equals(code)) {
      for (byte b : raw) {
        int v = b & 0xFF;
        if (v >= 0x80 && v <= 0x9F) {
          return false;
        }
      }
      return true;
    }
    try {
      javaCharset(code).newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(raw));
      return true;
    } catch (CharacterCodingException e) {
      return false;
    }
  }

  /** 宽松解码（无效字节替换为 U+FFFD），去掉末尾的空格和 NUL 填充。 */
  public static String decode(String code, byte[] raw) {
    String s = IR58.equals(code) ? decodeIr58(raw) : new String(raw, javaCharset(code));
    return stripPadding(s);
  }

  static Charset javaCharset(String code) {
    return switch (code) {
      case UTF8 -> StandardCharsets.UTF_8;
      case GB18030 -> Charset.forName("GB18030");
      case GBK -> Charset.forName("GBK");
      case LATIN1 -> StandardCharsets.ISO_8859_1;
      default -> throw unknown(code);
    };
  }

  static String stripPadding(String s) {
    int end = s.length();
    while (end > 0 && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\0')) {
      end--;
    }
    return s.substring(0, end);
  }

  private static String decodeIr58(byte[] raw) {
    return SpecificCharacterSet.valueOf(dicomValue(IR58)).decode(raw, VALUE_DELIMITER);
  }

  private static boolean contains(byte[] raw, byte b) {
    for (byte x : raw) {
      if (x == b) {
        return true;
      }
    }
    return false;
  }

  private static int indexOf(byte[] raw, byte[] pattern) {
    outer:
    for (int i = 0; i + pattern.length <= raw.length; i++) {
      for (int j = 0; j < pattern.length; j++) {
        if (raw[i + j] != pattern[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  private static KnifeException unknown(String alias) {
    return new KnifeException(ErrorCode.INVALID_ARGUMENT,
        "不支持的字符集 '" + alias + "'，可选：utf8、gb18030、gbk、ir58、latin1");
  }
}
