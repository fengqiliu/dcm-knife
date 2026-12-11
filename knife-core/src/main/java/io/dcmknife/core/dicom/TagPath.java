package io.dcmknife.core.dicom;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.ElementDictionary;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.VR;

/**
 * tag 路径：{@code PatientName}、{@code 00100010}、{@code (0010,0010)}、{@code 0010,0010}、
 * {@code Seq[0].Keyword}，可加 {@code :VR} 后缀（如 {@code 00091001:LO}）。私有 tag 必须用十六进制写法。
 */
public final class TagPath {
  private static final Pattern SEGMENT = Pattern.compile("^(.+?)(?:\\[(\\d{1,6})])?$");
  private static final Pattern PAREN = Pattern.compile("^\\((\\p{XDigit}{4}),(\\p{XDigit}{4})\\)$");
  private static final Pattern COMMA = Pattern.compile("^(\\p{XDigit}{4}),(\\p{XDigit}{4})$");
  private static final Pattern HEX8 = Pattern.compile("^\\p{XDigit}{8}$");
  private static final Pattern KEYWORD = Pattern.compile("^[A-Za-z][A-Za-z0-9]*$");
  private static final Pattern VR_SUFFIX = Pattern.compile("^[A-Z]{2}$");

  private record Segment(int tag, int index) {}

  private final String text;
  private final List<Segment> segments;
  private final VR vr;

  private TagPath(String text, List<Segment> segments, VR vr) {
    this.text = text;
    this.segments = List.copyOf(segments);
    this.vr = vr;
  }

  public static TagPath parse(String input) {
    if (input == null || input.isBlank()) {
      throw invalid(input, "tag 路径不能为空");
    }
    String s = input.strip();
    VR vr = null;
    int colon = s.lastIndexOf(':');
    if (colon >= 0) {
      String vrText = s.substring(colon + 1).strip();
      if (!VR_SUFFIX.matcher(vrText).matches()) {
        throw invalid(input, "VR 后缀 '" + vrText + "' 不合法");
      }
      try {
        vr = VR.valueOf(vrText);
      } catch (IllegalArgumentException e) {
        throw invalid(input, "未知的 VR '" + vrText + "'");
      }
      s = s.substring(0, colon).strip();
    }
    String[] parts = s.split("\\.", -1);
    List<Segment> segments = new ArrayList<>(parts.length);
    for (int i = 0; i < parts.length; i++) {
      boolean leaf = i == parts.length - 1;
      Matcher m = SEGMENT.matcher(parts[i].strip());
      if (!m.matches()) {
        throw invalid(input, "无法解析 '" + parts[i] + "'");
      }
      int tag = parseTag(input, m.group(1));
      int index = m.group(2) == null ? -1 : Integer.parseInt(m.group(2));
      if (leaf && index >= 0) {
        throw invalid(input, "路径最后一段不能带序号");
      }
      if (!leaf && !isPrivate(tag) && ElementDictionary.vrOf(tag, null) != VR.SQ) {
        throw invalid(input, "'" + m.group(1) + "' 不是序列，不能继续向下访问");
      }
      segments.add(new Segment(tag, index));
    }
    return new TagPath(input.strip(), segments, vr);
  }

  /** 最后一段的 tag。 */
  public int leafTag() {
    return segments.getLast().tag();
  }

  /** 是否只有一段（不在序列里）。 */
  public boolean isTopLevel() {
    return segments.size() == 1;
  }

  /** 显式指定的 VR，没有时为 null。 */
  public VR vr() {
    return vr;
  }

  /** 设置值，按反斜杠拆成多值；空字符串设置为空值。中间的序列和项目不存在时自动创建。 */
  public void set(Attributes attrs, String value) {
    Attributes target = navigate(attrs, true);
    int tag = leafTag();
    VR useVr = vr != null ? vr : target.getVR(tag);
    if (useVr == null) {
      if (isPrivate(tag)) {
        throw invalid(text, "私有 tag 需要用 :VR 指定值表示法，例如 " + hex(tag) + ":LO");
      }
      useVr = ElementDictionary.vrOf(tag, null);
    }
    if (useVr == VR.SQ) {
      throw invalid(text, "不能直接给序列赋值，请指定序列项目中的 tag");
    }
    if (value == null || value.isEmpty()) {
      target.setNull(tag, useVr);
    } else {
      target.setString(tag, useVr, value.split("\\\\", -1));
    }
  }

  /** 删除叶子元素；路径不存在时什么也不做。 */
  public void remove(Attributes attrs) {
    Attributes target = navigate(attrs, false);
    if (target != null) {
      target.remove(leafTag());
    }
  }

  /** 读取值，多值用反斜杠连接；不存在时返回 null，存在但为空时返回空字符串。 */
  public String get(Attributes attrs) {
    Attributes target = navigate(attrs, false);
    int tag = leafTag();
    if (target == null || !target.contains(tag)) {
      return null;
    }
    String[] values = target.getStrings(tag);
    return values == null ? "" : String.join("\\", values);
  }

  @Override
  public String toString() {
    return text;
  }

  private Attributes navigate(Attributes attrs, boolean create) {
    Attributes cur = attrs;
    for (int i = 0; i < segments.size() - 1; i++) {
      Segment seg = segments.get(i);
      int index = Math.max(seg.index(), 0);
      Sequence sq = cur.getSequence(seg.tag());
      if (sq == null) {
        if (!create) {
          return null;
        }
        sq = cur.newSequence(seg.tag(), 1);
      }
      if (index < sq.size()) {
        cur = sq.get(index);
      } else if (!create) {
        return null;
      } else if (index == sq.size()) {
        Attributes item = new Attributes();
        sq.add(item);
        cur = item;
      } else {
        throw invalid(text, "序列 " + hex(seg.tag()) + " 只有 " + sq.size() + " 个项目，只能追加第 "
            + sq.size() + " 项");
      }
    }
    return cur;
  }

  private static int parseTag(String input, String token) {
    String t = token.strip();
    Matcher m = PAREN.matcher(t);
    if (!m.matches()) {
      m = COMMA.matcher(t);
    }
    if (m.matches()) {
      return Integer.parseUnsignedInt(m.group(1) + m.group(2), 16);
    }
    if (HEX8.matcher(t).matches()) {
      return Integer.parseUnsignedInt(t, 16);
    }
    if (KEYWORD.matcher(t).matches()) {
      int tag = ElementDictionary.tagForKeyword(t, null);
      if (tag != -1) {
        return tag;
      }
      throw invalid(input, "未知的关键字 '" + t + "'；私有 tag 请用十六进制写法，例如 00091001:LO");
    }
    throw invalid(input, "无法识别的 tag '" + t + "'");
  }

  private static boolean isPrivate(int tag) {
    return ((tag >>> 16) & 1) != 0;
  }

  static String hex(int tag) {
    return String.format("(%04X,%04X)", tag >>> 16, tag & 0xFFFF);
  }

  private static KnifeException invalid(String input, String detail) {
    return new KnifeException(ErrorCode.INVALID_ARGUMENT, "tag 路径 '" + input + "'：" + detail);
  }
}
