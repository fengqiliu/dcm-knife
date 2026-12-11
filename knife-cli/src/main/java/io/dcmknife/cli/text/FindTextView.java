package io.dcmknife.cli.text;

import io.dcmknife.cli.commands.FindCommand.FindView;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.result.CommandResult;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** find 的文本输出：按返回键输出列对齐的表格（中文按两个字符宽计算），序列项目展开成列。 */
public final class FindTextView {
  private static final Set<String> HIDDEN = Set.of("SpecificCharacterSet", "QueryRetrieveLevel");
  private static final int MAX_CELL = 40;

  private FindTextView() {}

  public static void render(CommandResult r, PrintStream out) {
    var v = (FindView) r.result();
    if (!r.ok() && r.diagnosis() instanceof AssociationReport report && v.finalStatus() == null) {
      DiagnosisTextView.render(report, out);
      return;
    }
    List<Map<String, String>> rows = new ArrayList<>();
    Set<String> columns = new LinkedHashSet<>();
    for (Map<String, Object> m : v.matches()) {
      Map<String, String> row = new LinkedHashMap<>();
      flatten(m, row);
      rows.add(row);
      columns.addAll(row.keySet());
    }
    if (!rows.isEmpty()) {
      List<String> cols = new ArrayList<>(columns);
      int[] widths = new int[cols.size()];
      for (int i = 0; i < cols.size(); i++) {
        widths[i] = width(cols.get(i));
        for (Map<String, String> row : rows) {
          widths[i] = Math.max(widths[i], width(cell(row.get(cols.get(i)))));
        }
      }
      out.println(line(cols, widths));
      for (Map<String, String> row : rows) {
        out.println(line(cols.stream().map(c -> cell(row.get(c))).toList(), widths));
      }
    }
    out.println("共 " + v.count() + " 条" + (v.truncated() ? "（已达到 --max-results 上限，已取消剩余结果）" : "")
        + (v.finalStatus() == null ? "" : "，最终状态 " + v.finalStatus().hex() + " " + v.finalStatus().messageZh()));
  }

  @SuppressWarnings("unchecked")
  private static void flatten(Map<String, Object> m, Map<String, String> row) {
    for (Map.Entry<String, Object> e : m.entrySet()) {
      if (HIDDEN.contains(e.getKey())) {
        continue;
      }
      Object value = e.getValue();
      if (value instanceof List<?> list && !list.isEmpty() && list.getFirst() instanceof Map) {
        flatten((Map<String, Object>) list.getFirst(), row);
      } else if (value instanceof List<?> list) {
        row.putIfAbsent(e.getKey(), String.join("\\", list.stream().map(String::valueOf).toList()));
      } else {
        row.putIfAbsent(e.getKey(), value == null ? "" : value.toString());
      }
    }
  }

  private static String cell(String s) {
    if (s == null) {
      return "";
    }
    return s.length() > MAX_CELL ? s.substring(0, MAX_CELL - 1) + "…" : s;
  }

  private static String line(List<String> cells, int[] widths) {
    var sb = new StringBuilder();
    for (int i = 0; i < cells.size(); i++) {
      String c = cells.get(i);
      sb.append(c).append(" ".repeat(widths[i] - width(c)));
      if (i < cells.size() - 1) {
        sb.append("  ");
      }
    }
    return sb.toString().stripTrailing();
  }

  /** 显示宽度：东亚宽字符记 2。 */
  static int width(String s) {
    int w = 0;
    for (int i = 0; i < s.length(); ) {
      int cp = s.codePointAt(i);
      w += isWide(cp) ? 2 : 1;
      i += Character.charCount(cp);
    }
    return w;
  }

  private static boolean isWide(int cp) {
    return (cp >= 0x1100 && cp <= 0x115F) || (cp >= 0x2E80 && cp <= 0xA4CF) || (cp >= 0xAC00 && cp <= 0xD7A3)
        || (cp >= 0xF900 && cp <= 0xFAFF) || (cp >= 0xFE30 && cp <= 0xFE4F) || (cp >= 0xFF00 && cp <= 0xFF60)
        || (cp >= 0xFFE0 && cp <= 0xFFE6) || (cp >= 0x20000 && cp <= 0x3FFFD);
  }
}
