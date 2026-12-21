package io.dcmknife.server;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeRef;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.hl7.Hl7Receiver;
import io.dcmknife.core.hl7.Hl7ReceiverOptions;
import io.dcmknife.core.mwl.MwlScp;
import io.dcmknife.core.mwl.MwlScpOptions;
import io.dcmknife.core.mwl.WorklistEditor;
import io.dcmknife.core.qr.MoveDestinations;
import io.dcmknife.core.qr.QrIndex;
import io.dcmknife.core.qr.QrScp;
import io.dcmknife.core.qr.QrScpOptions;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scp.ScpBase;
import io.dcmknife.core.scp.ScpSummary;
import io.dcmknife.core.scp.Startable;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.core.stgcmt.CommitFaults;
import io.dcmknife.core.stgcmt.CommitOptions;
import io.javalin.config.JavalinConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 四个本机监听器（Storage、MWL、QR、HL7）独立启停。每次启动使用新的日志，隔离旧关联的迟到事件。
 * Storage 与 QR 共用一个索引库：Storage 收到的文件立即写入索引。QR 的索引同步在后台线程进行，进度见快照的 index。
 */
final class ScpApi implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(ScpApi.class);
  private static final String HOST = "127.0.0.1";
  private final AppPaths paths;
  private final DiagnosisStore reports;
  private final NodeStore nodes;
  final Listener storage;
  final Listener mwl;
  final Listener qr;
  final Listener hl7;
  private QrIndex index;
  /** 创建 QR 服务；测试中替换以模拟启动失败。 */
  QrFactory qrFactory = QrScp::new;

  @FunctionalInterface
  interface QrFactory {
    ScpBase create(QrScpOptions opts, QrIndex index, MoveDestinations destinations, EventSink events,
        DiagnosisStore reports);
  }

  private final FileScope scope;

  ScpApi(AppPaths paths, DiagnosisStore reports, FileScope scope) {
    this.paths = paths;
    this.scope = scope;
    this.reports = reports;
    this.nodes = new NodeStore(paths);
    storage = new Listener("store", scope.defaultPath(paths.received(), "received"));
    mwl = new Listener("mwl", scope.defaultPath(paths.mwl().resolve("worklist.json"), "mwl/worklist.json"));
    qr = new Listener("qr", scope.defaultPath(paths.received(), "received"));
    hl7 = new Listener("hl7", scope.defaultPath(paths.data().resolve("hl7"), "hl7"));
  }

  private record Edit(String path, WorklistEditor.Document document) {}
  private record Import(String format, String text) {}
  private record Reindex(String path) {}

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
    for (Listener listener : List.of(storage, mwl, qr, hl7)) {
      String base = "/api/scp/" + listener.kind;
      cfg.routes.get(base, ctx -> ctx.json(listener.snapshot()));
      cfg.routes.post(base + "/start", ctx -> ctx.json(listener.start(UiServer.body(ctx, Options.class))));
      cfg.routes.post(base + "/stop", ctx -> ctx.json(listener.stop()));
    }
    cfg.routes.post("/api/scp/qr/reindex", ctx -> ctx.json(qr.reindex(UiServer.body(ctx, Reindex.class).path())));
  }

  /** 正在运行或索引的模拟服务名称，供关闭窗口前提示。 */
  List<String> running() {
    var names = new ArrayList<String>();
    if (storage.working()) names.add("Storage 模拟服务");
    if (mwl.working()) names.add("MWL 模拟服务");
    if (qr.working()) names.add("QR 模拟服务");
    if (hl7.working()) names.add("HL7 模拟服务");
    return names;
  }

  /** 首次使用时打开索引库，界面启动不因索引库问题失败。 */
  private synchronized QrIndex index() {
    if (index == null) {
      index = QrIndex.open(paths.indexDb());
    }
    return index;
  }

  /** 逐个关闭监听器：某个失败不影响其余的关闭；抛出第一个异常，其余附在 suppressed 中。 */
  @Override
  public void close() {
    Throwable failure = null;
    try {
      for (Listener listener : List.of(storage, mwl, qr, hl7)) {
        try {
          listener.close();
        } catch (RuntimeException | Error e) {
          LOG.warn("关闭 {} 监听器失败：{}", listener.kind, e.getMessage());
          if (failure == null) {
            failure = e;
          } else {
            failure.addSuppressed(e);
          }
        }
      }
    } finally {
      synchronized (this) {
        if (index != null) {
          index.close();
        }
      }
    }
    if (failure instanceof RuntimeException e) {
      throw e;
    }
    if (failure instanceof Error e) {
      throw e;
    }
  }

  /**
   * 启动请求。{@code commit} 只用于 store，缺省为启用存储承诺、auto 回报；{@code mpps} 只用于 mwl，缺省为启用；
   * {@code ack}、{@code ackDelay}（秒）只用于 hl7，含义同 scp hl7 的选项。
   */
  record Options(String aet, Integer port, String path, Commit commit, Boolean mpps, String ack, Integer ackDelay) {
    Options(String aet, Integer port, String path, Commit commit, Boolean mpps) {
      this(aet, port, path, commit, mpps, null, null);
    }

    Options(String aet, Integer port, String path) {
      this(aet, port, path, null, null);
    }
  }

  /** Storage 的存储承诺设置，各项含义同 scp store 的 --commit-* 选项；null 表示缺省。 */
  record Commit(Boolean enabled, String reply, String replyTo, Integer replyPort, List<String> failUids,
      Integer failEvery, String failReason, Integer delaySeconds) {}

  record Snapshot(boolean running, Path path, ScpSummary summary, List<Entry> events,
      Map<String, Object> index, String error) {}

  /** 一条事件；{@code data} 只在界面需要展开详情的事件上给出（启动、承诺请求与回报、MPPS），其余为 null。 */
  record Entry(Instant time, String event, String detail, Map<String, Object> data) {}

  /** 快照中带出原始字段的事件。 */
  private static final Set<String> WITH_DATA = Set.of("scp_started", "commit_request", "commit_report",
      "mpps_received", "hl7_received");

  static CommitOptions commitOptions(Commit c) {
    if (c == null) {
      return CommitOptions.DEFAULT;
    }
    String reply = c.reply() == null || c.reply().isBlank() ? "auto" : c.reply().strip().toLowerCase(Locale.ROOT);
    CommitOptions.ReplyMode mode = switch (reply) {
      case "auto" -> CommitOptions.ReplyMode.AUTO;
      case "same" -> CommitOptions.ReplyMode.SAME;
      case "new" -> CommitOptions.ReplyMode.NEW;
      default -> throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "回报方式只能是 auto、same 或 new");
    };
    String replyTo = c.replyTo() == null || c.replyTo().isBlank() ? null : c.replyTo().strip();
    if (replyTo != null) {
      try {
        NodeRef.parse(replyTo);
      } catch (KnifeException e) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "回报目标应为节点名或 AE@主机:端口：" + e.getMessage());
      }
    }
    if (c.replyPort() != null && (c.replyPort() < 1 || c.replyPort() > 65535)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "回报端口须在 1–65535 范围内");
    }
    if (c.failEvery() != null && c.failEvery() <= 0) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "“每 N 个失败”的 N 必须大于 0");
    }
    if (c.delaySeconds() != null && c.delaySeconds() < 0) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "回报延迟不能为负数");
    }
    if (c.delaySeconds() != null && c.delaySeconds() > CommitOptions.MAX_DELAY_SECONDS) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "回报延迟最多 " + CommitOptions.MAX_DELAY_SECONDS + " 秒");
    }
    int reason = CommitFaults.DEFAULT_REASON;
    if (c.failReason() != null && !c.failReason().isBlank()) {
      String s = c.failReason().strip().toLowerCase(Locale.ROOT);
      try {
        reason = s.startsWith("0x") ? Integer.parseInt(s.substring(2), 16) : Integer.parseInt(s);
      } catch (NumberFormatException e) {
        reason = -1;
      }
      if (reason < 0 || reason > 0xFFFF) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "失败原因应为 0x0000–0xFFFF 的状态码，如 0x0110");
      }
    }
    Set<String> uids = new LinkedHashSet<>();
    if (c.failUids() != null) {
      c.failUids().stream().filter(u -> u != null && !u.isBlank()).map(String::strip).forEach(uids::add);
    }
    return new CommitOptions(!Boolean.FALSE.equals(c.enabled()), mode, replyTo, c.replyPort(),
        new CommitFaults(uids, c.failEvery(), reason),
        Duration.ofSeconds(c.delaySeconds() == null ? 0 : c.delaySeconds()));
  }

  // 回调不得等待启停锁，stop() 会等关联报告生成。
  private static final class Log {
    private final ArrayDeque<Entry> recent = new ArrayDeque<>();
    private volatile Map<String, Object> index;
    private volatile String error;

    synchronized void accept(KnifeEvent event) {
      var data = event.data();
      if (event.event().equals("index_progress")) {
        index = data;
        if (!Boolean.TRUE.equals(data.get("done"))) {
          return;
        }
      }
      String detail = switch (event.event()) {
        case "association" -> {
          var report = (AssociationReport) data.get("report");
          yield (report.remote() == null ? "" : report.remote().aet() + " · ") + report.outcome();
        }
        case "file_stored" -> data.get("callingAet") + " · " + data.get("path")
            + (Boolean.TRUE.equals(data.get("duplicate")) ? "（已替换）" : "");
        case "store_failed" -> data.get("status") + " · " + data.get("messageZh");
        case "mwl_query" -> data.get("callingAet") + " · 匹配 " + data.get("matches") + " 条";
        case "index_progress" -> "扫描 " + data.get("scanned") + " 个文件 · 新增 " + data.get("indexed") + " · 删除 "
            + data.get("removed") + " · 无法识别 " + data.get("failed");
        case "qr_query" -> data.get("callingAet") + " · " + data.get("level") + " · 匹配 " + data.get("matches") + " 条";
        case "qr_retrieve" -> data.get("callingAet") + " · " + data.get("op")
            + (data.get("destination") == null ? "" : " → " + data.get("destination")) + " · 成功 "
            + data.get("completed") + " · 失败 " + data.get("failed")
            + (Boolean.TRUE.equals(data.get("canceled")) ? " · 已取消" : "");
        case "commit_request" -> data.get("callingAet") + " · " + data.get("count") + " 个实例"
            + (data.get("diagnosis") == null ? "" : " · 已拒绝：" + data.get("diagnosis"));
        case "commit_report" -> (Boolean.TRUE.equals(data.get("ok")) ? "已回报" : "回报失败") + " · "
            + ("new".equals(data.get("mode")) ? "新开关联" : "原关联")
            + (data.get("destination") == null ? "" : " → " + data.get("destination")) + " · 成功 "
            + data.get("succeeded") + " · 失败 " + data.get("failed");
        case "mpps_received" -> data.get("callingAet") + " · " + ("create".equals(data.get("op")) ? "N-CREATE"
            : "N-SET") + " · " + data.get("status") + " · " + data.get("responseStatus");
        case "hl7_received" -> data.get("remote") + " · " + data.getOrDefault("type", "无法识别") + " · 控制 ID "
            + data.getOrDefault("controlId", "无") + " · "
            + (Boolean.TRUE.equals(data.get("ackSent")) ? "应答 " + data.get("ackCode") : "未应答");
        case "hl7_connection" -> data.get("remote") + " · 消息 " + data.get("messages") + " 条"
            + (data.get("error") instanceof Map<?, ?> e ? " · " + e.get("message") : "");
        case "error", "warning" -> String.valueOf(data.get("message"));
        default -> "";
      };
      recent.addFirst(new Entry(event.ts(), event.event(), detail,
          WITH_DATA.contains(event.event()) ? data : null));
      if (recent.size() > 100) {
        recent.removeLast();
      }
    }

    void fail(String message) {
      error = message;
      accept(KnifeEvent.of("error", Map.of("message", message)));
    }

    synchronized List<Entry> entries() {
      return List.copyOf(recent);
    }
  }

  final class Listener {
    private final String kind;
    private Path path;
    private Startable active;
    /** 正在停止的服务：停止可能要等后台工作十几秒，期间不持锁，快照照常返回（仍显示运行中）。 */
    private Startable stopping;
    private ScpSummary last;
    private Log log = new Log();
    private Thread worker;
    private boolean closed;

    Listener(String kind, Path path) {
      this.kind = kind;
      this.path = path;
    }

    synchronized Snapshot start(Options request) {
      if (closed || active != null || busy()) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请刷新页面检查模拟服务状态");
      }
      Node.validateAet(request.aet());
      if (request.port() == null || request.port() < 0 || request.port() > 65535) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "监听端口须在 0–65535 范围内");
      }
      Path target = scope.tree(request.path());
      var next = new Log();
      Startable service;
      switch (kind) {
        case "store" -> {
          prepareDirectory(target);
          CommitOptions commit = commitOptions(request.commit());
          service = new StorageScp(new StorageScpOptions(request.aet(), HOST, request.port(), target,
              Set.of(), Set.of(), Set.of(), null, commit), next::accept, reports, indexOrNull(), nodes);
        }
        case "mwl" -> service = new MwlScp(new MwlScpOptions(request.aet(), HOST, request.port(), target, Set.of(),
            !Boolean.FALSE.equals(request.mpps()), paths.data().resolve("mpps")), next::accept, reports);
        case "hl7" -> {
          var options = new Hl7ReceiverOptions(request.aet(), HOST, request.port(), target,
              Hl7ReceiverOptions.AckMode.parse(request.ack() == null ? "aa" : request.ack()),
              Duration.ofSeconds(request.ackDelay() == null ? 0 : request.ackDelay()));
          prepareDirectory(target);
          service = new Hl7Receiver(options, next::accept);
        }
        default -> {
          if (!Files.isDirectory(target)) {
            throw new KnifeException(ErrorCode.FILE_NOT_FOUND, "影像目录 " + target)
                .withHint("请选择已存在的目录，默认是 Storage 的接收目录");
          }
          service = qrFactory.create(new QrScpOptions(request.aet(), HOST, request.port(), target, Set.of()),
              index(), new MoveDestinations(nodes), next::accept, reports);
        }
      }
      path = target;
      log = next;
      if (kind.equals("qr")) {
        // 索引可能需要几分钟：后台同步后再监听，期间界面轮询快照中的 index。
        // Error（内存不足、sqlite 本地库链接失败等）也要接住，否则线程静默结束、界面一直显示运行中
        active = service;
        worker = background("dcmknife-qr-start", () -> {
          try {
            service.start();
          } catch (Throwable e) {
            failed(service, next, e);
          }
        });
      } else {
        service.start();
        active = service;
      }
      return snapshot();
    }

    synchronized Snapshot reindex(String requested) {
      if (closed || active != null || busy()) {
        throw new KnifeException(ErrorCode.JOB_BUSY, "QR 服务运行中或正在索引，请先停止服务再重新索引");
      }
      Path target = scope.tree(requested);
      if (!Files.isDirectory(target)) {
        throw new KnifeException(ErrorCode.FILE_NOT_FOUND, "影像目录 " + target);
      }
      QrIndex idx = index();
      var next = new Log();
      path = target;
      log = next;
      worker = background("dcmknife-qr-reindex", () -> {
        try {
          idx.sync(target, p -> next.accept(KnifeEvent.of("index_progress", QrScp.progress(p))), this::isClosed);
        } catch (Throwable e) {
          LOG.warn("重新索引失败：{}", describe(e), e);
          next.fail(describe(e));
        }
      });
      return snapshot();
    }

    private synchronized boolean isClosed() {
      return closed;
    }

    synchronized boolean working() {
      return active != null || busy();
    }

    private boolean busy() {
      return worker != null && worker.isAlive();
    }

    private synchronized void failed(Startable service, Log target, Throwable e) {
      LOG.warn("QR 服务启动失败：{}", describe(e), e instanceof RuntimeException ? null : e);
      target.fail(describe(e));
      if (active == service) {
        active = null;
      }
    }

    /** 停止服务；在锁外等待服务停下，同时到来的停止请求等前一个做完。 */
    Snapshot stop() {
      Startable service;
      synchronized (this) {
        while (stopping != null) {
          try {
            wait();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return snapshot();
          }
        }
        if (active == null) {
          return snapshot();
        }
        service = active;
        stopping = service;
      }
      try {
        service.stop();
      } finally {
        synchronized (this) {
          last = service.port() > 0 ? service.summary() : last;
          if (active == service) {
            active = null;
          }
          stopping = null;
          log.accept(KnifeEvent.of("scp_stopped", null));
          notifyAll();
        }
      }
      return snapshot();
    }

    synchronized Snapshot snapshot() {
      ScpSummary summary = active == null ? last : active.port() > 0 ? active.summary() : null;
      return new Snapshot(active != null, path, summary, log.entries(), log.index, log.error);
    }

    void close() {
      synchronized (this) {
        closed = true;
      }
      stop();
    }
  }

  private static void prepareDirectory(Path target) {
    try {
      Files.createDirectories(target);
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法创建接收目录 " + target, e);
    }
    if (!Files.isWritable(target)) {
      throw new KnifeException(ErrorCode.IO_ERROR, "接收目录不可写 " + target);
    }
  }

  /** 界面显示的错误信息；Error 和没有信息的异常带上类型名。 */
  private static String describe(Throwable e) {
    if (e instanceof KnifeException k) {
      return k.toError().message();
    }
    return e instanceof RuntimeException && e.getMessage() != null ? e.getMessage() : String.valueOf(e);
  }

  private QrIndex indexOrNull() {
    try {
      return index();
    } catch (KnifeException e) {
      LOG.warn("索引库不可用，Storage 收图不写入索引：{}", e.getMessage());
      return null;
    }
  }

  private static Thread background(String name, Runnable task) {
    Thread t = new Thread(task, name);
    t.setDaemon(true);
    t.start();
    return t;
  }
}
