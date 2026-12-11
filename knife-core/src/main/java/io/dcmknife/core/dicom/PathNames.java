package io.dcmknife.core.dicom;

/** 把 DICOM 值转换成可以安全用作文件名或目录名的片段。 */
public final class PathNames {
  public static final String EMPTY = "_EMPTY_";

  private PathNames() {}

  /** 把 {@code <>:"/\|?*} 和控制字符替换为 {@code _}，去掉首尾空格和末尾的点；结果为空时返回 {@code _EMPTY_}。 */
  public static String safeSegment(String value) {
    if (value == null) {
      return EMPTY;
    }
    var sb = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      sb.append(c < 0x20 || c == 0x7F || "<>:\"/\\|?*".indexOf(c) >= 0 ? '_' : c);
    }
    String s = sb.toString().strip();
    int end = s.length();
    while (end > 0 && (s.charAt(end - 1) == '.' || Character.isWhitespace(s.charAt(end - 1)))) {
      end--;
    }
    s = s.substring(0, end);
    return s.isEmpty() ? EMPTY : s;
  }
}
