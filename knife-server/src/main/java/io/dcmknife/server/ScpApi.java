package io.dcmknife.server;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.mwl.MwlScp;
import io.dcmknife.core.mwl.MwlScpOptions;
import io.dcmknife.core.mwl.WorklistEditor;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scp.ScpBase;
import io.dcmknife.core.scp.ScpSummary;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.javalin.config.JavalinConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;

/** 两个本机监听器独立启停。每次启动使用新的日志，隔离旧关联的迟到事件。 */
final class ScpApi implements AutoCloseable {
  private static final String HOST = "127.0.0.1";
  private final DiagnosisStore reports;
  private final Listener storage;
  private final Listener mwl;

  private final FileScope scope;

  ScpApi(AppPaths paths, DiagnosisStore reports, FileScope scope) {
    this.scope = scope;
    this.reports = reports;
    storage = new Listener("store", scope.defaultPath(paths.received(), "received"));
    mwl = new Listener("mwl", scope.defaultPath(paths.mwl().resolve("worklist.json"), "mwl/worklist.json"));
  }

  private record Edit(String path, WorklistEditor.Document document) {}
  private record Import(String format, String text) {}

  void register(JavalinConfig cfg) {
    String list = "/api/scp/mwl/worklist";
    cfg.routes.post(list + "/open", ctx -> {
      var edit = UiServer.body(ctx, Edit.class);
      ctx.json(WorklistEditor.open(scope.path(edit.path())));
    });
    cfg.routes.post(list + "/import", ctx -> {
      var source = UiServer.body(ctx, Import.class);
      ctx.json(WorklistEditor.parseImport(source.format(), source.text()));
    });
    cfg.routes.post(list + "/save", ctx -> {
      var edit = UiServer.body(ctx, Edit.class);
      ctx.json(WorklistEditor.save(scope.path(edit.path()), edit.document()));
    });
    for (Listener listener : List.of(storage, mwl)) {
      String base = "/api/scp/" + listener.kind;
      cfg.routes.get(base, ctx -> ctx.json(listener.snapshot()));
      cfg.routes.post(base + "/start", ctx -> ctx.json(listener.start(UiServer.body(ctx, Options.class))));
      cfg.routes.post(base + "/stop", ctx -> ctx.json(listener.stop()));
    }
  }

  @Override
  public void close() {
    try {
      storage.close();
    } finally {
      mwl.close();
    }
  }

  private record Options(String aet, Integer port, String path) {}
  private record Snapshot(boolean running, Path path, ScpSummary summary, List<Entry> events) {}
  private record Entry(Instant time, String event, String detail) {}

  // 回调不得等待启停锁，stop() 会等关联报告生成。
  private static final class Log {
    private final ArrayDeque<Entry> recent = new ArrayDeque<>();

    synchronized void accept(KnifeEvent event) {
      var data = event.data();
      String detail = switch (event.event()) {
        case "association" -> {
          var report = (AssociationReport) data.get("report");
          yield (report.remote() == null ? "" : report.remote().aet() + " · ") + report.outcome();
        }
        case "file_stored" -> data.get("callingAet") + " · " + data.get("path")
            + (Boolean.TRUE.equals(data.get("duplicate")) ? "（已替换）" : "");
        case "store_failed" -> data.get("status") + " · " + data.get("messageZh");
        case "mwl_query" -> data.get("callingAet") + " · 匹配 " + data.get("matches") + " 条";
        default -> "";
      };
      recent.addFirst(new Entry(event.ts(), event.event(), detail));
      if (recent.size() > 100) {
        recent.removeLast();
      }
    }

    synchronized List<Entry> entries() {
      return List.copyOf(recent);
    }
  }

  private final class Listener {
    private final String kind;
    private Path path;
    private ScpBase active;
    private ScpSummary last;
    private Log log = new Log();
    private boolean closed;

    Listener(String kind, Path path) {
      this.kind = kind;
      this.path = path;
    }

    synchronized Snapshot start(Options request) {
      if (closed || active != null) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请刷新页面检查模拟服务状态");
      }
      Node.validateAet(request.aet());
      if (request.port() == null || request.port() < 0 || request.port() > 65535) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "监听端口须在 0–65535 范围内");
      }
      Path target = scope.tree(request.path());
      var next = new Log();
      ScpBase service;
      if (kind.equals("store")) {
        try {
          Files.createDirectories(target);
        } catch (IOException e) {
          throw new KnifeException(ErrorCode.IO_ERROR, "无法创建接收目录 " + target, e);
        }
        if (!Files.isWritable(target)) {
          throw new KnifeException(ErrorCode.IO_ERROR, "接收目录不可写 " + target);
        }
        service = new StorageScp(new StorageScpOptions(request.aet(), HOST, request.port(), target,
            Set.of(), Set.of(), Set.of(), null), next::accept, reports);
      } else {
        service = new MwlScp(new MwlScpOptions(request.aet(), HOST, request.port(), target, Set.of()),
            next::accept, reports);
      }
      service.start();
      active = service;
      path = target;
      log = next;
      return snapshot();
    }

    synchronized Snapshot stop() {
      if (active != null) {
        active.stop();
        last = active.summary();
        active = null;
        log.accept(KnifeEvent.of("scp_stopped", null));
      }
      return snapshot();
    }

    synchronized Snapshot snapshot() {
      return new Snapshot(active != null, path, active == null ? last : active.summary(), log.entries());
    }

    synchronized void close() {
      closed = true;
      stop();
    }
  }
}
