package io.dcmknife.core.hl7;

import io.dcmknife.core.charset.CharsetCandidates;
import io.dcmknife.core.charset.CharsetReport.Verdict;
import io.dcmknife.core.hl7.Hl7Charset.TextField;
import io.dcmknife.core.hl7.Hl7Message.Field;
import io.dcmknife.core.hl7.Hl7Message.Finding;
import io.dcmknife.core.hl7.Hl7Message.Segment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 解析一条消息并诊断编码。先解码再按分隔符拆字段：GBK、GB18030 汉字的第二个字节可能等于 {@code |}、{@code ^}、
 * {@code \}、{@code ~}，按字节拆分会拆坏汉字。
 */
public final class Hl7Inspector {
  private static final int RAW_HEX_LIMIT = 64;
  private static final Pattern SEGMENT_NAME = Pattern.compile("[A-Z][A-Z0-9]{2}");

  private Hl7Inspector() {}

  /** @param message {@link Hl7Files#split} 给出的一条消息 */
  public static Hl7Message inspect(byte[] message) {
    // MSH-18 之前的字段也可能含汉字，先按内容判断的编码取出声明
    String detected = Hl7Charset.detect(message);
    String declared = declaration(parse(message, detected == null ? CharsetCandidates.LATIN1 : detected));
    String code = declared == null ? null : Hl7Charset.codeOf(declared);

    Verdict verdict;
    String suggested = null;
    if (!Hl7Charset.hasNonAscii(message)) {
      verdict = Verdict.NO_NON_ASCII;
    } else if (declared == null) {
      verdict = Verdict.UNDECLARED_NON_ASCII;
      suggested = detected;
    } else if (CharsetCandidates.UTF8.equals(code) && Hl7Charset.truncatedUtf8(message, 1, 1)) {
      verdict = Verdict.OK; // 声明没有错，残缺的字符由 findings 指出
    } else if (code == null || !CharsetCandidates.strictlyValid(code, message)) {
      verdict = Verdict.MISMATCH_SUSPECTED;
      suggested = detected;
    } else {
      suggested = Hl7Charset.contradiction(code, message);
      verdict = suggested == null ? Verdict.OK : Verdict.MISMATCH_SUSPECTED;
    }
    String used = suggested != null ? suggested
        : verdict == Verdict.OK ? code
        : verdict == Verdict.NO_NON_ASCII ? CharsetCandidates.UTF8 : CharsetCandidates.LATIN1;

    List<Segment> segments = parse(message, used);
    List<TextField> textFields = textFields(message, used);
    var charset = new Hl7Charset(declared, verdict, suggested, used, textFields,
        describe(verdict, declared, suggested));
    var parsed = new Hl7Message(null, null, null, charset, List.of(), segments);
    String type = parsed.value("MSH-9").orElse(null);
    String controlId = parsed.value("MSH-10").orElse(null);
    String version = parsed.value("MSH-12").orElse(null);
    return new Hl7Message(type, controlId, version, charset, findings(type, controlId, version, segments, broken(message, segments, used)),
        segments);
  }

  /** MSH-18 第一个非空的重复。 */
  private static String declaration(List<Segment> segments) {
    var header = new Hl7Message(null, null, null, null, List.of(), segments);
    String repetition = header.value("MSH-2").filter(v -> v.length() > 1).map(v -> v.substring(1, 2)).orElse("~");
    return header.value("MSH-18").stream().flatMap(v -> Arrays.stream(v.split(Pattern.quote(repetition))))
        .map(String::strip).filter(v -> !v.isEmpty()).findFirst().orElse(null);
  }

  private static List<Segment> parse(byte[] message, String code) {
    String text = new String(message, Hl7Charset.charset(code));
    String separator = text.substring(3, 4);
    List<Segment> segments = new ArrayList<>();
    Map<String, Integer> counts = new HashMap<>();
    for (String line : text.split("\r")) {
      String[] parts = line.split(Pattern.quote(separator), -1);
      boolean valid = SEGMENT_NAME.matcher(parts[0]).matches();
      String name = valid ? parts[0] : Hl7Message.INVALID_SEGMENT;
      List<Field> fields = new ArrayList<>();
      if (!valid) {
        add(fields, name, 0, line);
      } else if (name.equals("MSH")) {
        add(fields, name, 1, separator);
        for (int i = 1; i < parts.length; i++) {
          add(fields, name, i + 1, parts[i]);
        }
      } else {
        for (int i = 1; i < parts.length; i++) {
          add(fields, name, i, parts[i]);
        }
      }
      segments.add(new Segment(name, counts.merge(name, 1, Integer::sum), List.copyOf(fields)));
    }
    return List.copyOf(segments);
  }

  private static void add(List<Field> fields, String segment, int number, String value) {
    if (!value.isEmpty()) {
      String path = segment + "-" + number;
      fields.add(new Field(path, Hl7Names.of(path), value));
    }
  }

  /**
   * 拆分时所用的编码。UTF-8 汉字的字节不会等于分隔符，可按 Latin-1 逐字节拆分，这样能原样取回残缺字符的字节；
   * GBK、GB18030 必须先解码。
   */
  private static String splittable(String used) {
    return used.equals(CharsetCandidates.UTF8) ? CharsetCandidates.LATIN1 : used;
  }

  /** 解码后有替换字符的字段位置。 */
  private static List<String> broken(byte[] message, List<Segment> segments, String used) {
    if (!used.equals(CharsetCandidates.UTF8) || CharsetCandidates.strictlyValid(used, message)) {
      return List.of();
    }
    return segments.stream().flatMap(s -> s.fields().stream()).filter(f -> f.value().contains("\uFFFD"))
        .map(Field::hl7Path).distinct().toList();
  }

  private static List<TextField> textFields(byte[] message, String used) {
    String splitCode = splittable(used);
    List<TextField> out = new ArrayList<>();
    for (Segment s : parse(message, splitCode)) {
      for (Field f : s.fields()) {
        byte[] raw = f.value().getBytes(Hl7Charset.charset(splitCode));
        if (!Hl7Charset.hasNonAscii(raw)) {
          continue;
        }
        Map<String, String> decodings = new LinkedHashMap<>();
        List<String> validIn = new ArrayList<>();
        for (String code : Hl7Charset.CANDIDATES) {
          decodings.put(code, CharsetCandidates.decode(code, raw));
          if (CharsetCandidates.strictlyValid(code, raw)) {
            validIn.add(code);
          }
        }
        String hex = HexFormat.ofDelimiter(" ").withUpperCase()
            .formatHex(raw, 0, Math.min(raw.length, RAW_HEX_LIMIT));
        out.add(new TextField(f.hl7Path(), hex, decodings, validIn));
      }
    }
    return out;
  }

  private static String describe(Verdict verdict, String declared, String suggested) {
    String advice = suggested == null ? "没有候选编码能完整解码，请对照各编码的解码结果人工判断"
        : "内容更像 " + Hl7Charset.displayName(suggested);
    if (verdict == Verdict.MISMATCH_SUSPECTED && !Hl7Charset.recognized(declared)) {
      return "MSH-18 的编码声明无法识别；" + advice;
    }
    return switch (verdict) {
      case NO_NON_ASCII -> "消息全是 ASCII，不涉及编码问题";
      case OK -> "MSH-18 声明的 " + declared + " 与内容一致";
      case UNDECLARED_NON_ASCII -> "MSH-18 没有声明编码，但消息含非 ASCII 字符；" + advice;
      case MISMATCH_SUSPECTED -> "MSH-18 声明的 " + declared + " 与内容不符；" + advice;
    };
  }

  private static List<Finding> findings(String type, String controlId, String version, List<Segment> segments,
      List<String> broken) {
    List<Finding> out = new ArrayList<>();
    if (type == null) {
      out.add(new Finding("MISSING_MESSAGE_TYPE", "缺少 MSH-9 消息类型，接收方通常会拒收"));
    }
    if (controlId == null) {
      out.add(new Finding("MISSING_CONTROL_ID", "缺少 MSH-10 消息控制 ID，应答无法与消息对应"));
    }
    if (version == null) {
      out.add(new Finding("MISSING_VERSION", "缺少 MSH-12 版本号，接收方可能拒收"));
    }
    if (!broken.isEmpty()) {
      out.add(new Finding("BROKEN_CHARACTER", String.join("、", broken) + " 含不完整的 UTF-8 字符，多为发送方按字节数截断了字段"));
    }
    long invalid = segments.stream().filter(s -> s.name().equals(Hl7Message.INVALID_SEGMENT)).count();
    if (invalid > 0) {
      out.add(new Finding("INVALID_SEGMENT",
          "有 " + invalid + " 行不是有效的段，可能是字段内的换行没有转义（应写成 \\.br\\ 或重复 OBX 段）"));
    }
    return out;
  }
}
