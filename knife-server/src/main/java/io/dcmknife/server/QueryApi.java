package io.dcmknife.server;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.config.SettingsStore;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scu.FindRequest;
import io.dcmknife.core.scu.FindService;
import io.dcmknife.core.scu.Level;
import io.javalin.config.JavalinConfig;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.dcm4che3.util.UIDUtils;

/** 基线层级查询。每次请求只查询一个层级，分页由界面在有界结果集上完成。 */
final class QueryApi {
  private static final Map<Level, Set<String>> FIELDS = Map.of(
      Level.PATIENT, Set.of("PatientID", "PatientName", "PatientBirthDate", "PatientSex"),
      Level.STUDY, Set.of("StudyInstanceUID", "StudyDate", "StudyID", "StudyDescription",
          "AccessionNumber", "ModalitiesInStudy"),
      Level.SERIES, Set.of("SeriesInstanceUID", "SeriesNumber", "Modality", "SeriesDescription"),
      Level.IMAGE, Set.of("SOPInstanceUID", "SOPClassUID", "InstanceNumber"));

  private record Query(String node, String model, String level, Map<String, String> keys, Integer maxResults) {}

  private record Response(String queryId, @JsonUnwrapped FindService.FindResult result) {}

  private QueryApi() {}

  static void register(JavalinConfig cfg, NodeStore nodes, SettingsStore settings, DiagnosisStore reports,
      TaskRegistry tasks, FileScope scope, java.nio.file.Path defaultDir) {
    var selections = new QuerySelections();
    new RetrieveApi(nodes, settings, reports, tasks, selections, scope).register(cfg);
    cfg.routes.get("/api/query/get-defaults", ctx ->
        ctx.json(Map.of("outputDir", scope.defaultPath(defaultDir, "retrieved").toString())));
    cfg.routes.post("/api/query/find", ctx -> {
      var body = UiServer.body(ctx, Query.class);
      var request = prepare(nodes, body);
      try (var connector = new ScuConnector(settings.load().localAet(), Timeouts.defaults(), false, reports)) {
        var result = new FindService().find(connector, request);
        String id = result.error() == null && result.count() > 0 ? selections.save(request, result.matches()) : null;
        ctx.json(new Response(id, result));
      }
    });
  }

  private static FindRequest prepare(NodeStore nodes, Query body) {
    if (body.node() == null || body.node().isBlank()) throw invalid("请选择目标节点");
    Level level;
    try {
      level = Level.valueOf(body.level() == null ? "" : body.level());
    } catch (IllegalArgumentException e) {
      throw invalid("查询层级无效");
    }
    if (!FIELDS.containsKey(level)) throw invalid("请选择患者、检查、序列或影像层级");
    boolean patientRoot = "patient-root".equals(body.model());
    if (!patientRoot && !"study-root".equals(body.model())) throw invalid("请选择有效的查询模型");
    if (!patientRoot && level == Level.PATIENT) throw invalid("患者层级必须使用 Patient Root");
    int max = body.maxResults() == null ? FindRequest.DEFAULT_MAX_RESULTS : body.maxResults();
    if (max < 1 || max > 1000) throw invalid("单次查询上限须在 1–1000 之间");

    Map<String, String> values = body.keys() == null ? Map.of() : body.keys();
    boolean belowStudy = level == Level.SERIES || level == Level.IMAGE;
    if (patientRoot && level != Level.PATIENT) {
      String id = values.get("PatientID");
      if (id == null || id.isBlank() || id.contains("*") || id.contains("?") || id.contains("\\")) {
        throw invalid("Patient Root 下钻需要单个明确的患者 ID");
      }
    }
    if (belowStudy) requireUid(values, "StudyInstanceUID");
    if (level == Level.IMAGE) requireUid(values, "SeriesInstanceUID");
    var keys = new LinkedHashMap<TagPath, String>();
    for (var entry : values.entrySet()) {
      String key = entry.getKey();
      String value = entry.getValue();
      if (value == null || value.isBlank()) continue;
      boolean allowed = FIELDS.get(level).contains(key)
          || patientRoot && key.equals("PatientID")
          || !patientRoot && level == Level.STUDY && FIELDS.get(Level.PATIENT).contains(key)
          || belowStudy && key.equals("StudyInstanceUID")
          || level == Level.IMAGE && key.equals("SeriesInstanceUID");
      if (!allowed) throw invalid("当前模型和层级不支持查询条件 " + key);
      if (key.endsWith("UID")) requireUid(values, key);
      keys.put(TagPath.parse(key), value.strip());
    }
    var node = nodes.find(body.node()).orElseThrow(() -> new KnifeException(ErrorCode.NODE_NOT_FOUND, body.node()));
    return new FindRequest(node, level, keys, List.of(), body.model(), max);
  }

  private static void requireUid(Map<String, String> values, String key) {
    String value = values.get(key);
    if (value == null || !UIDUtils.isValid(value.strip())) throw invalid("请提供有效的 " + key);
  }

  private static KnifeException invalid(String message) {
    return new KnifeException(ErrorCode.INVALID_ARGUMENT, message).withHint("请核对查询模型、层级和上级标识后重试");
  }
}
