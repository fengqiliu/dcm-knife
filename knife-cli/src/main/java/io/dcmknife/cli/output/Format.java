package io.dcmknife.cli.output;

import java.util.List;
import java.util.Locale;

/** 输出格式。 */
public enum Format {
  TEXT,
  JSON,
  JSONL;

  public boolean isJson() {
    return this != TEXT;
  }

  /** 解析失败时返回 null。 */
  public static Format parseOrNull(String value) {
    if (value == null) {
      return null;
    }
    try {
      return valueOf(value.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /**
   * 在原始参数中查找 {@code --format}，用于参数解析失败、拿不到解析结果的情况。找不到或值非法时返回 TEXT。
   */
  public static Format sniff(List<String> args) {
    Format found = TEXT;
    for (int i = 0; i < args.size(); i++) {
      String a = args.get(i);
      if (a.equals("--")) {
        break;
      }
      String value = null;
      if (a.equals("--format") && i + 1 < args.size()) {
        value = args.get(i + 1);
      } else if (a.startsWith("--format=")) {
        value = a.substring("--format=".length());
      }
      Format f = parseOrNull(value);
      if (f != null) {
        found = f;
      }
    }
    return found;
  }
}
