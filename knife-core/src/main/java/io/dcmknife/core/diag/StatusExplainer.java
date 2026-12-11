package io.dcmknife.core.diag;

import io.dcmknife.core.diag.StatusInfo.Category;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** 把 DIMSE 状态码解释成中文：先查 {@code status-codes.tsv} 精确匹配，再按区间兜底。 */
public final class StatusExplainer {
  private static final Map<Integer, StatusInfo> TABLE = load();

  private StatusExplainer() {}

  public static StatusInfo explain(int status) {
    StatusInfo exact = TABLE.get(status);
    if (exact != null) {
      return exact;
    }
    String hex = hex(status);
    if (status == 0x0000) {
      return new StatusInfo(hex, Category.SUCCESS, "成功", "");
    }
    if (status == 0xFF00 || status == 0xFF01) {
      return new StatusInfo(hex, Category.PENDING, "处理中", "");
    }
    if (status == 0xFE00) {
      return new StatusInfo(hex, Category.CANCEL, "已取消", "");
    }
    if ((status & 0xFF00) == 0xA700) {
      return new StatusInfo(hex, Category.FAILURE, "存储空间不足（Out of resources）", "请对方清理磁盘空间");
    }
    if ((status & 0xFF00) == 0xA900) {
      return new StatusInfo(hex, Category.FAILURE, "数据集与 SOP 类不匹配", "检查数据集是否符合该 SOP 类");
    }
    if ((status & 0xF000) == 0xC000) {
      return new StatusInfo(hex, Category.FAILURE, "无法处理（Cannot understand）", "对方无法处理该数据集，查看对方日志");
    }
    if ((status & 0xF000) == 0xB000) {
      return new StatusInfo(hex, Category.WARNING, "警告（对方已处理，但有调整）", "查看对方日志了解具体调整");
    }
    return new StatusInfo(hex, Category.FAILURE, "未知的失败状态", "查看对方日志或厂商的 DICOM 一致性声明");
  }

  /** 是否在 tsv 中有精确说明。 */
  public static boolean isKnown(int status) {
    return TABLE.containsKey(status);
  }

  public static String hex(int status) {
    return String.format("0x%04X", status & 0xFFFF);
  }

  private static Map<Integer, StatusInfo> load() {
    Map<Integer, StatusInfo> map = new HashMap<>();
    try (InputStream in = StatusExplainer.class.getResourceAsStream("status-codes.tsv")) {
      if (in == null) {
        throw new IllegalStateException("缺少资源 status-codes.tsv");
      }
      var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
      reader.readLine(); // 表头
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.isBlank()) {
          continue;
        }
        String[] cols = line.split("\t", -1);
        int code = Integer.parseInt(cols[0].strip(), 16);
        String hint = cols.length > 3 ? cols[3].strip() : "";
        map.put(code, new StatusInfo(hex(code), Category.valueOf(cols[1].strip().toUpperCase(Locale.ROOT)),
            cols[2].strip(), hint));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return Map.copyOf(map);
  }
}
