package io.dcmknife.server;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scu.FindRequest;
import io.dcmknife.core.scu.Level;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.dcm4che3.util.UIDUtils;

/** 只留检索必需的唯一键，按查询行号取回，绝不使用浏览器提交的匹配表达式进行获取。 */
final class QuerySelections {
  private static final long TTL = Duration.ofMinutes(30).toNanos();
  private final Map<String, Snapshot> queries = new LinkedHashMap<>();

  record Snapshot(Node source, Level level, boolean patientRoot, List<Map<String, String>> rows, long created) {}

  synchronized String save(FindRequest request, List<Map<String, Object>> matches) {
    boolean patientRoot = "patient-root".equals(request.model());
    var requested = new LinkedHashMap<String, String>();
    request.keys().forEach((key, value) -> requested.put(key.toString(), value));
    var rows = matches.stream().map(row -> identifiers(request.level(), patientRoot, requested, row)).toList();
    String id = UUID.randomUUID().toString();
    if (queries.size() >= 32) queries.remove(queries.keySet().iterator().next());
    queries.put(id, new Snapshot(request.node(), request.level(), patientRoot, rows, System.nanoTime()));
    return id;
  }

  synchronized Snapshot get(String id) {
    var query = queries.get(id);
    if (query == null || System.nanoTime() - query.created() >= TTL) {
      queries.remove(id);
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "查询结果已失效，请重新查询");
    }
    return query;
  }

  private static Map<String, String> identifiers(Level level, boolean patientRoot,
      Map<String, String> requested, Map<String, Object> row) {
    var keys = new LinkedHashMap<String, String>();
    String leaf = switch (level) {
      case PATIENT -> "PatientID";
      case STUDY -> "StudyInstanceUID";
      case SERIES -> "SeriesInstanceUID";
      case IMAGE -> "SOPInstanceUID";
      default -> throw new IllegalArgumentException("不支持的获取层级");
    };
    for (String field : List.of("PatientID", "StudyInstanceUID", "SeriesInstanceUID", "SOPInstanceUID")) {
      if (field.equals("PatientID") && !patientRoot) continue;
      String expected = requested.get(field);
      Object actual = row.get(field);
      if (actual != null && !(actual instanceof String)) return Map.of();
      String value = actual == null ? "" : actual.toString().strip();
      if (value.isEmpty() && !field.equals(leaf)) value = expected;
      if (value == null || value.isBlank()) return Map.of();
      if (field.equals("PatientID")) {
        if (value.contains("*") || value.contains("?") || value.contains("\\")) return Map.of();
        if (level == Level.PATIENT && expected != null && (expected.contains("*") || expected.contains("?"))) {
          expected = null;
        }
      } else if (!UIDUtils.isValid(value)) {
        return Map.of();
      }
      if (expected != null && !expected.equals(value)) return Map.of();
      keys.put(field, value);
      if (field.equals(leaf)) break;
    }
    return Map.copyOf(keys);
  }
}
