package io.dcmknife.core.scu;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.dicom.TagPath;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * C-FIND 请求。
 *
 * @param keys 匹配键（值可以含通配符、日期区间）；MWL 查询时 SPS 中的键可以直接写顶层关键字
 * @param returnKeys 在层级默认返回键之外额外要求返回的键
 * @param model {@code study-root}、{@code patient-root}，null 时按层级选择
 * @param maxResults 最多接收的结果数，达到后发送 C-CANCEL
 */
public record FindRequest(Node node, Level level, Map<TagPath, String> keys, List<TagPath> returnKeys,
    String model, int maxResults) {
  public static final int DEFAULT_MAX_RESULTS = 1000;

  public FindRequest {
    keys = Collections.unmodifiableMap(new LinkedHashMap<>(keys == null ? Map.of() : keys));
    returnKeys = returnKeys == null ? List.of() : List.copyOf(returnKeys);
    maxResults = maxResults <= 0 ? DEFAULT_MAX_RESULTS : maxResults;
  }
}
