package io.dcmknife.core.scu;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.ProductionGuard;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.AssociationFailure;
import io.dcmknife.core.net.Connected;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.StorageSopClasses;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scp.InstanceReceiver;
import io.dcmknife.core.scp.ReceivedFileWriter;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.DimseRSPHandler;
import org.dcm4che3.net.PDVInputStream;
import org.dcm4che3.net.Priority;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCStoreSCP;

/**
 * C-MOVE（对方向另一个 AE 发送）和 C-GET（对方在同一关联上发回 C-STORE），默认使用 Study Root 模型。
 * 子操作计数取自最后一个带计数的响应。
 */
public class RetrieveService {
  private final EventSink progress;
  private final StopSignal stop;
  private final List<Node> knownNodes;
  private Duration cancelGrace = DEFAULT_CANCEL_GRACE;

  public RetrieveService() {
    this(EventSink.NOOP, StopSignal.NEVER);
  }

  public RetrieveService(EventSink progress, StopSignal stop) {
    this(progress, stop, List.of());
  }

  /** @param knownNodes 节点配置；move 的目标地址与其中某个生产节点相同时按该生产节点要求确认 */
  public RetrieveService(EventSink progress, StopSignal stop, List<Node> knownNodes) {
    this.progress = progress;
    this.stop = stop;
    this.knownNodes = List.copyOf(knownNodes);
  }

  /** 发出 C-CANCEL 后等待最终响应的时长，超过后中止关联。 */
  public static final Duration DEFAULT_CANCEL_GRACE = Duration.ofSeconds(5);

  /** 修改发出 C-CANCEL 后等待最终响应的时长（测试用）。 */
  public RetrieveService withCancelGrace(Duration grace) {
    this.cancelGrace = grace;
    return this;
  }

  private static final Pattern UID_FORMAT = Pattern.compile("[0-9]+(\\.[0-9]+)*");

  /**
   * @param finalStatus 最终响应的状态，关联没有建立或中途出错时为 null
   * @param failedSopInstanceUids 对方在最终响应中列出的失败 SOP 实例
   * @param storedFiles 仅 get：收到并保存的文件
   * @param error 失败原因（关联失败、DIMSE 失败状态），成功或只有部分子操作失败时为 null
   */
  public record RetrieveResult(int completed, int failed, int warning, int remaining, StatusInfo finalStatus,
      List<String> failedSopInstanceUids, List<String> storedFiles, AssociationReport report, KnifeError error) {}

  public RetrieveResult move(ScuConnector connector, RetrieveRequest req) {
    validateLevel(req);
    return moveWithModel(connector, req, UID.StudyRootQueryRetrieveInformationModelMove);
  }

  /** Patient Root 查询结果使用相同模型获取，避免把患者级请求降级为检查级。 */
  public RetrieveResult movePatientRoot(ScuConnector connector, RetrieveRequest req) {
    validatePatientRoot(req);
    return moveWithModel(connector, req, UID.PatientRootQueryRetrieveInformationModelMove);
  }

  private static void validatePatientRoot(RetrieveRequest req) {
    if (req.level() != Level.PATIENT) validateLevel(req);
    String id = req.keys().entrySet().stream()
        .filter(e -> e.getKey().isTopLevel() && e.getKey().leafTag() == Tag.PatientID)
        .map(Map.Entry::getValue).filter(java.util.Objects::nonNull).findFirst().orElse("");
    if (id.isBlank() || id.contains("*") || id.contains("?") || id.contains("\\")) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "Patient Root 获取需要单个明确的患者 ID");
    }
  }

  private RetrieveResult moveWithModel(ScuConnector connector, RetrieveRequest req, String cuid) {
    String dest = req.destinationAet();
    if (dest == null || dest.isBlank() || dest.length() > 16 || dest.indexOf('\\') >= 0) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--dest 必须是 1–16 个字符的 AE Title，且不含反斜杠");
    }
    ProductionGuard.check(req.node(), knownNodes, req.confirmProduction());

    var rq = new AAssociateRQ();
    rq.addPresentationContext(new PresentationContext(1, cuid, UID.ExplicitVRLittleEndian,
        UID.ImplicitVRLittleEndian));
    Attributes keys = buildKeys(req);
    return run(connector, req, rq, "C-MOVE", List.of(), (as, handler) -> {
      String ts = as.getTransferSyntaxesFor(cuid).iterator().next();
      as.cmove(cuid, Priority.NORMAL, keys, ts, dest, handler);
    });
  }

  public RetrieveResult get(ScuConnector connector, RetrieveRequest req, EventSink events) {
    validateLevel(req);
    return getWithModel(connector, req, events, UID.StudyRootQueryRetrieveInformationModelGet);
  }

  public RetrieveResult getPatientRoot(ScuConnector connector, RetrieveRequest req, EventSink events) {
    validatePatientRoot(req);
    return getWithModel(connector, req, events, UID.PatientRootQueryRetrieveInformationModelGet);
  }

  private RetrieveResult getWithModel(ScuConnector connector, RetrieveRequest req, EventSink events, String cuid) {
    if (req.outputDir() == null) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请指定收图目录");
    }
    for (String uid : req.extraSopClasses()) {
      if (uid == null || uid.length() > 64 || !UID_FORMAT.matcher(uid).matches()) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--sop-class 必须是 SOP 类 UID，当前为 '" + uid + "'");
      }
    }
    int pcs = 1 + StorageSopClasses.withExtra(req.extraSopClasses()).size();
    if (pcs > StorageSopClasses.MAX_PRESENTATION_CONTEXTS) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "表示上下文共 " + pcs + " 个，超过上限 "
          + StorageSopClasses.MAX_PRESENTATION_CONTEXTS + "；请减少 --sop-class");
    }

    var rq = new AAssociateRQ();
    rq.addPresentationContext(new PresentationContext(1, cuid, UID.ExplicitVRLittleEndian,
        UID.ImplicitVRLittleEndian));
    StorageSopClasses.addTo(rq, req.extraSopClasses());
    Attributes keys = buildKeys(req);
    List<String> stored = Collections.synchronizedList(new ArrayList<>());
    connector.registerScpService(new GetStore(new InstanceReceiver(new ReceivedFileWriter(req.outputDir()), events), stored));
    return run(connector, req, rq, "C-GET", stored, (as, handler) -> {
      var syntaxes = as.getTransferSyntaxesFor(cuid);
      if (syntaxes.isEmpty()) {
        throw new KnifeException(ErrorCode.NO_ACCEPTED_PRESENTATION_CONTEXT, "对方未接受所选模型的 C-GET 表示上下文")
            .withHint("查看诊断报告的表示上下文，确认对端启用了 Study Root C-GET 及兼容的传输语法");
      }
      as.cget(cuid, Priority.NORMAL, keys, syntaxes.iterator().next(), handler);
    });
  }

  private interface Invocation {
    void send(Association as, DimseRSPHandler handler) throws IOException, InterruptedException;
  }

  private RetrieveResult run(ScuConnector connector, RetrieveRequest req, AAssociateRQ rq, String operation,
      List<String> stored, Invocation invocation) {
    Connected conn;
    try {
      conn = connector.connect(req.node(), rq, stop);
    } catch (AssociationFailure f) {
      return new RetrieveResult(0, 0, 0, 0, null, List.of(), List.of(), f.report(), f.error());
    }
    try (conn) {
      var handler = new Collector(conn.as(), progress);
      KnifeError error = null;
      try {
        if (stop.stopped()) {
          return new RetrieveResult(0, 0, 0, 0, null, List.of(), List.of(), conn.finish(), null);
        }
        invocation.send(conn.as(), handler);
        var waiting = new AtomicBoolean(true);
        // 停止时发 C-CANCEL；对方在宽限时间内没有给出最终响应就中止关联
        Runnable detach = stop.onStop(() -> {
          handler.requestCancel(conn.as());
          CompletableFuture.delayedExecutor(cancelGrace.toMillis(), TimeUnit.MILLISECONDS).execute(() -> {
            if (waiting.get() && handler.finalStatus == null) {
              conn.as().abort();
            }
          });
        });
        try {
          conn.as().waitForOutstandingRSP();
        } finally {
          waiting.set(false);
          detach.run();
        }
        conn.report().operationDone();
        if (handler.finalStatus == null) {
          error = ErrorCode.PEER_CLOSED.toError("没有收到最终响应");
          conn.report().failed(error);
        } else if (handler.finalStatus.category() == StatusInfo.Category.FAILURE) {
          StatusInfo s = handler.finalStatus;
          KnifeError base = ErrorCode.DIMSE_FAILURE.toError(operation + " 状态 " + s.hex() + "：" + s.messageZh());
          String hint = s.hintZh().isEmpty() ? base.hint() : s.messageZh() + "。" + s.hintZh();
          if (handler.failed > 0 && "C-GET".equals(operation)) {
            hint += "；" + handler.failed + " 个子操作失败，常见原因是对方发送的 SOP 类没有协商，可用 --sop-class 追加";
          }
          error = new KnifeError(base.code(), base.message(), hint);
          conn.report().failed(error);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        conn.report().failed(e);
        error = conn.report().error();
      } catch (Exception e) {
        conn.report().failed(e);
        error = conn.report().error();
      }
      if (handler.finalStatus == null && stop.stopped()) {
        error = ErrorCode.STOPPED.toError("已按要求停止；发出 C-CANCEL 后对方没有给出最终响应，关联已中止");
        conn.report().failed(error);
      }
      AssociationReport report = conn.finish();
      List<String> files;
      synchronized (stored) {
        files = List.copyOf(stored);
      }
      return new RetrieveResult(handler.completed, handler.failed, handler.warning, handler.remaining,
          handler.finalStatus, handler.failedUids, files, report, error);
    }
  }

  private static void validateLevel(RetrieveRequest req) {
    if (req.level() != Level.STUDY && req.level() != Level.SERIES && req.level() != Level.IMAGE) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--level 只能是 STUDY、SERIES 或 IMAGE");
    }
  }

  private static Attributes buildKeys(RetrieveRequest req) {
    var keys = new Attributes();
    boolean nonAscii = req.keys().values().stream().anyMatch(v -> v != null && v.chars().anyMatch(c -> c > 0x7F));
    if (nonAscii) {
      keys.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    }
    keys.setString(Tag.QueryRetrieveLevel, VR.CS, req.level().name());
    for (Map.Entry<TagPath, String> e : req.keys().entrySet()) {
      e.getKey().set(keys, e.getValue() == null ? "" : e.getValue());
    }
    return keys;
  }

  /** C-MOVE/C-GET 的 0xB000 表示“子操作完成但有失败”，与 C-STORE 的 0xB000（数据元素被修改）含义不同。 */
  static StatusInfo explain(int status) {
    if (status == 0xB000) {
      return new StatusInfo("0xB000", StatusInfo.Category.WARNING,
          "子操作已完成，但有失败（Sub-operations complete, one or more failures）",
          "查看 failedSopInstanceUids 和对方日志");
    }
    return StatusExplainer.explain(status);
  }

  /** 记录最后一个带计数的响应和最终状态。 */
  private static final class Collector extends DimseRSPHandler {
    volatile int completed;
    volatile int failed;
    volatile int warning;
    volatile int remaining;
    volatile StatusInfo finalStatus;
    volatile List<String> failedUids = List.of();

    private final EventSink progress;

    Collector(Association as, EventSink progress) {
      super(as.nextMessageID());
      this.progress = progress;
    }

    void requestCancel(Association as) {
      if (finalStatus != null) return;
      try {
        cancel(as);
        progress.emit(KnifeEvent.of("retrieve_cancel", Map.of("cancel", "SENT")));
      } catch (IOException | RuntimeException e) {
        progress.emit(KnifeEvent.of("retrieve_cancel", Map.of("cancel", "SEND_FAILED")));
      }
    }

    @Override
    public void onDimseRSP(Association as, Attributes cmd, Attributes data) {
      super.onDimseRSP(as, cmd, data);
      completed = cmd.getInt(Tag.NumberOfCompletedSuboperations, completed);
      failed = cmd.getInt(Tag.NumberOfFailedSuboperations, failed);
      warning = cmd.getInt(Tag.NumberOfWarningSuboperations, warning);
      remaining = cmd.getInt(Tag.NumberOfRemainingSuboperations, remaining);
      int status = cmd.getInt(Tag.Status, -1);
      if (Status.isPending(status)) {
        progress.emit(KnifeEvent.of("retrieve_pending", Map.of(
            "completed", completed, "failed", failed, "warning", warning, "remaining", remaining,
            "remainingKnown", cmd.containsValue(Tag.NumberOfRemainingSuboperations))));
      } else {
        finalStatus = explain(status);
        String[] uids = data == null ? null : data.getStrings(Tag.FailedSOPInstanceUIDList);
        if (uids != null) {
          failedUids = List.of(uids);
        }
      }
    }
  }

  /** C-GET 时在同一关联上接收 C-STORE：落盘并发出 file_stored 事件。 */
  private static final class GetStore extends BasicCStoreSCP {
    private final InstanceReceiver receiver;
    private final List<String> stored;

    GetStore(InstanceReceiver receiver, List<String> stored) {
      super("*");
      this.receiver = receiver;
      this.stored = stored;
    }

    @Override
    protected void store(Association as, PresentationContext pc, Attributes rq, PDVInputStream data,
        Attributes rsp) throws IOException {
      stored.add(receiver.receive(as, pc, rq, data).path().toString());
    }
  }
}
