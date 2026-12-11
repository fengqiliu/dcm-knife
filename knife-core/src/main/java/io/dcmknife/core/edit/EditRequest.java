package io.dcmknife.core.edit;

import io.dcmknife.core.dicom.TagPath;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * edit 请求：先删除，再设置。{@code outputDir} 与 {@code inPlace} 二选一。
 *
 * @param sets 要设置的值，按插入顺序执行；值中的反斜杠分隔多值
 */
public record EditRequest(
    List<Path> inputs, Map<TagPath, String> sets, List<TagPath> deletes, Path outputDir, boolean inPlace) {

  public EditRequest {
    inputs = List.copyOf(inputs);
    sets = Collections.unmodifiableMap(new LinkedHashMap<>(sets == null ? Map.of() : sets));
    deletes = deletes == null ? List.of() : List.copyOf(deletes);
  }
}
