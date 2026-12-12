package io.dcmknife.core.scu;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.dicom.TagPath;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * C-MOVE / C-GET 请求，默认使用 Study Root 模型。
 *
 * @param level STUDY、SERIES 或 IMAGE
 * @param keys 检索键；QueryRetrieveLevel 由 {@code level} 决定
 * @param destinationAet 移动目标 AE，仅 move 使用
 * @param outputDir 收图目录，仅 get 使用
 * @param confirmProduction 生产节点确认，仅 move 检查（get 不向对方发送数据）
 * @param extraSopClasses get 时在默认存储 SOP 类之外追加提议的 SOP 类 UID
 */
public record RetrieveRequest(Node node, Level level, Map<TagPath, String> keys, String destinationAet,
    Path outputDir, String confirmProduction, List<String> extraSopClasses) {

  public RetrieveRequest {
    keys = Collections.unmodifiableMap(new LinkedHashMap<>(keys == null ? Map.of() : keys));
    extraSopClasses = extraSopClasses == null ? List.of() : List.copyOf(extraSopClasses);
  }
}
