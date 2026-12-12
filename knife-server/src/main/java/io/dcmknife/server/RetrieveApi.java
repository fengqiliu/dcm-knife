package io.dcmknife.server;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.config.ProductionGuard;
import io.dcmknife.core.config.SettingsStore;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.StorageSopClasses;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scu.RetrieveRequest;
import io.dcmknife.core.scu.RetrieveService;
import io.javalin.config.JavalinConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.dcm4che3.util.UIDUtils;

record RetrieveApi(NodeStore nodes, SettingsStore settings, DiagnosisStore reports, TaskRegistry tasks,
    QuerySelections selections, FileScope scope) {
  private record Move(String queryId, List<Integer> rows, String destinationAet, List<String> confirmations) {}
  private record Get(String queryId, List<Integer> rows, String outputDir, List<String> extraSopClasses) {}
  private record Plan(String destination, String confirmation, Path output, List<String> extra) {
    boolean get() {
      return output != null;
    }
  }
  private record Item(int row, Map<String, String> keys, RetrieveService.RetrieveResult response,
      int received, int duplicates, String state, long elapsedMs) {}
  private record Retry(String taskId, List<String> confirmations) {}

  void register(JavalinConfig cfg) {
    cfg.routes.post("/api/query/retry", ctx -> {
      var retry = UiServer.body(ctx, Retry.class);
      ctx.status(202).json(tasks.retry(retry.taskId(), view -> {
        var batch = view.batch();
        return batch.output() != null
            ? get(new Get(batch.queryId(), view.retryRows(), batch.output(), batch.extra()))
            : move(new Move(batch.queryId(), view.retryRows(), batch.destination(), retry.confirmations()));
      }));
    });
    cfg.routes.post("/api/query/move", ctx -> ctx.status(202).json(move(UiServer.body(ctx, Move.class))));
    cfg.routes.post("/api/query/get", ctx -> ctx.status(202).json(get(UiServer.body(ctx, Get.class))));
  }

  private QuerySelections.Snapshot select(String id, List<Integer> rows, List<Node> saved) {
    var query = selections.get(id);
    if (rows == null || rows.isEmpty() || rows.size() > 50) {
      throw invalid("每批请选择 1–50 条查询结果");
    }
    var selected = new LinkedHashSet<Map<String, String>>();
    for (Integer row : rows) {
      if (row == null || row < 0 || row >= query.rows().size()) throw invalid("选择的行号无效，请重新查询");
      var keys = query.rows().get(row);
      if (keys.isEmpty()) throw invalid("第 " + (row + 1) + " 条标识缺失或冲突，无法获取");
      if (!selected.add(keys)) throw invalid("选择了重复的检索标识，请取消重复选择");
    }
    if (!saved.contains(query.source())) throw invalid("源节点配置已变化，请重新查询");
    return query;
  }

  private TaskSnapshot move(Move body) {
    var saved = nodes.list();
    var query = select(body.queryId(), body.rows(), saved);
    String dest = body.destinationAet() == null ? "" : body.destinationAet().strip();
    Node.validateAet(dest);
    if (!dest.matches("[ -~]+") || dest.contains("*") || dest.contains("?")) {
      throw invalid("请填写明确的 ASCII 目标 AE Title");
    }
    var confirmations = body.confirmations() == null ? List.<String>of() : body.confirmations();
    String sourceConfirmation = confirmations.stream().filter(query.source().name()::equals).findFirst().orElse(null);
    for (Node node : saved) {
      if (node.equals(query.source()) || dest.equalsIgnoreCase(node.aet().strip())) {
        ProductionGuard.check(node, confirmations.contains(node.name()) ? node.name()
            : confirmations.isEmpty() ? null : "");
      }
    }
    return start(body.queryId(), query, body.rows(), new Plan(dest, sourceConfirmation, null, List.of()));
  }

  private TaskSnapshot get(Get body) {
    var query = select(body.queryId(), body.rows(), nodes.list());
    var extra = body.extraSopClasses() == null ? List.<String>of() : body.extraSopClasses();
    if (extra.stream().anyMatch(uid -> uid == null || !UIDUtils.isValid(uid))) {
      throw invalid("附加 Storage SOP 类必须是有效的 UID");
    }
    if (StorageSopClasses.withExtra(extra).size() + 1 > StorageSopClasses.MAX_PRESENTATION_CONTEXTS) {
      throw invalid("表示上下文超过 128 个，请减少附加 SOP 类");
    }
    Path output = scope.tree(body.outputDir());
    try {
      Files.createDirectories(output);
      if (!Files.isWritable(output)) throw invalid("收图目录不可写");
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法创建收图目录，请检查路径及写入权限", e);
    }
    return start(body.queryId(), query, body.rows(), new Plan(null, null, output, extra));
  }

  private TaskSnapshot start(String id, QuerySelections.Snapshot query, List<Integer> rows, Plan plan) {
    String local = settings.load().localAet();
    String title = (plan.get() ? "C-GET " : "C-MOVE ") + query.source().name() + " → "
        + (plan.get() ? plan.output() : plan.destination()) + " · " + query.level();
    return tasks.start(plan.get() ? "get" : "move", title, "retrieve:" + id,
        (events, stop) -> {
          var batch = new RetrieveProgress.Batch(id, query.source().name(), query.level().name(), List.copyOf(rows),
              plan.destination(), plan.get() ? plan.output().toString() : null, plan.extra());
          events.emit(KnifeEvent.of("retrieve_batch", Map.of("batch", batch)));
          return run(query, rows, plan, local, events, stop);
        });
  }

  private Object run(QuerySelections.Snapshot query, List<Integer> rows, Plan plan, String local,
      EventSink events, StopSignal stop) {
    var results = new ArrayList<Item>();
    int failed = 0;
    progress(events, 0, 0, rows.size());
    for (int row : rows) {
      if (stop.stopped()) break;
      long started = System.nanoTime();
      events.emit(KnifeEvent.of("retrieve_row", Map.of("row", row)));
      var keys = new LinkedHashMap<TagPath, String>();
      query.rows().get(row).forEach((key, value) -> keys.put(TagPath.parse(key), value));
      var request = new RetrieveRequest(query.source(), query.level(), keys, plan.destination(), plan.output(),
          plan.confirmation(), plan.extra());
      RetrieveService.RetrieveResult response;
      var duplicates = new AtomicInteger();
      try (var connector = new ScuConnector(local, Timeouts.defaults(), false, reports)) {
        var service = new RetrieveService(events, stop);
        if (plan.get()) {
          EventSink receiver = event -> {
            if (Boolean.TRUE.equals(event.data().get("duplicate"))) duplicates.incrementAndGet();
            events.emit(event);
          };
          response = query.patientRoot() ? service.getPatientRoot(connector, request, receiver)
              : service.get(connector, request, receiver);
        } else {
          response = query.patientRoot() ? service.movePatientRoot(connector, request) : service.move(connector, request);
        }
      }
      int count = response.storedFiles().size();
      // 路径由任务的 recent 保存，避免每次轮询都携带整批路径。
      if (count > 0) {
        response = new RetrieveService.RetrieveResult(response.completed(), response.failed(), response.warning(),
            response.remaining(), response.finalStatus(), response.failedSopInstanceUids(), List.of(),
            response.report(), response.error());
      }
      boolean cancelled = response.finalStatus() != null
          && response.finalStatus().category() == StatusInfo.Category.CANCEL;
      boolean notSent = stop.stopped() && response.finalStatus() == null && response.error() == null;
      boolean problem = response.error() != null || response.failed() > 0 || !response.failedSopInstanceUids().isEmpty()
          || plan.get() && count < response.completed() || cancelled || response.finalStatus() == null;
      String state = notSent ? "NOT_SENT" : cancelled ? "CANCELLED" : problem ? "FAILED" : "SUCCEEDED";
      if (notSent) break;
      if (problem && !(cancelled && stop.stopped())) failed++;
      results.add(new Item(row, query.rows().get(row), response, count, duplicates.get(), state,
          (System.nanoTime() - started) / 1_000_000));
      events.emit(KnifeEvent.of("retrieve_done", Map.of("completed", response.completed(),
          "warning", response.warning(), "failed", response.failed(), "retry", problem)));
      progress(events, results.size(), failed, rows.size());
      if (!plan.get() && response.finalStatus() != null && "0xA801".equals(response.finalStatus().hex())) break;
    }
    if (failed == 0) return results;
    return new TaskRegistry.FailedResult(results, ErrorCode.DIMSE_FAILURE.toError(
        failed + " 条获取存在失败或取消，未执行 " + (rows.size() - results.size()) + " 条，请核对逐项响应"));
  }

  private static void progress(EventSink events, int done, int failed, int total) {
    events.emit(KnifeEvent.of("progress", Map.of("done", done, "failed", failed, "total", total)));
  }

  private static KnifeException invalid(String detail) {
    return new KnifeException(ErrorCode.INVALID_ARGUMENT, detail).withHint("请核对查询结果和获取设置后重试");
  }
}
