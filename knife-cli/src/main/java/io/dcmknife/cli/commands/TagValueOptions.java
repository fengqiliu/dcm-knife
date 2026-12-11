package io.dcmknife.cli.commands;

import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 解析 {@code TAG=值} 形式的选项（find/move/get 的 -k，edit 的 --set）。 */
final class TagValueOptions {
  private TagValueOptions() {}

  /** @param option 报错时显示的选项名，例如 {@code -k} */
  static Map<TagPath, String> parse(List<String> items, String option) {
    Map<TagPath, String> parsed = new LinkedHashMap<>();
    for (String item : items) {
      int eq = item.indexOf('=');
      if (eq <= 0) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, option + " 需要写成 TAG=值，当前为 '" + item + "'");
      }
      parsed.put(TagPath.parse(item.substring(0, eq)), item.substring(eq + 1));
    }
    return parsed;
  }
}
