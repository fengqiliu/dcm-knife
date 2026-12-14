package io.dcmknife.core.stgcmt;

import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import java.io.IOException;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Commands;
import org.dcm4che3.net.Dimse;
import org.dcm4che3.net.DimseRSPHandler;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.AbstractDicomService;
import org.dcm4che3.net.service.DicomServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Storage Commitment Push Model 的 SCP：收到 N-ACTION 后立即回成功响应，然后在后台判定结果，按回报方式发
 * N-EVENT-REPORT。发出 {@code commit_request} 和 {@code commit_report} 事件。
 */
public final class CommitService extends AbstractDicomService {
  private static final Logger LOG = LoggerFactory.getLogger(CommitService.class);
  /** Storage Commitment Push Model 的固定 SOP 实例 UID。 */
  public static final String INSTANCE_UID = UID.StorageCommitmentPushModelInstance;

  /**
   * 时限。
   *
   * @param stopExtra 停止时在 {@code --commit-delay} 之外再等回报的时间
   * @param reportResponse 在原关联上发出 N-EVENT-REPORT 后等待设备应答的时间
   */
  public record Timing(Duration stopExtra, Duration reportResponse) {
    public static final Timing DEFAULT = new Timing(Duration.ofSeconds(15), Duration.ofSeconds(30));
  }

  private final CommitOptions opts;
  private final CommitLookup lookup;
  private final EventSink events;
  private final ReplyTargets targets;
  private final String localAet;
  private final DiagnosisStore store;
  private final Consumer<AssociationReport> outbound;
  private final Timing timing;
  /** 测试用：确认原关联可用之后、在原关联上发送之前调用。 */
  private final Consumer<Association> beforeSameReport;
  private final AtomicInteger requests = new AtomicInteger();
  /** 停止时到限：中止仍在建立中的回报关联。 */
  private final StopSignal abandoned = new StopSignal();
  /** 正在新开关联发送回报的数量；停止时等它们收尾（保存诊断报告）后再关线程池。 */
  private final AtomicInteger sending = new AtomicInteger();
  private final AtomicInteger reportsFailed = new AtomicInteger();
  private final Set<Job> pending = ConcurrentHashMap.newKeySet();

  /**
   * @param targets 新开关联回报的目标
   * @param localAet 新开关联时本机的 AE
   * @param store 新开关联的诊断报告保存位置，null 表示不保存
   * @param outbound 新开关联的诊断报告（服务停止后到达的不再转交）
   */
  public CommitService(CommitOptions opts, CommitLookup lookup, EventSink events, ReplyTargets targets,
      String localAet, DiagnosisStore store, Consumer<AssociationReport> outbound) {
    this(opts, lookup, events, targets, localAet, store, outbound, Timing.DEFAULT);
  }

  /** @param timing 时限，null 为 {@link Timing#DEFAULT} */
  public CommitService(CommitOptions opts, CommitLookup lookup, EventSink events, ReplyTargets targets,
      String localAet, DiagnosisStore store, Consumer<AssociationReport> outbound, Timing timing) {
    this(opts, lookup, events, targets, localAet, store, outbound, timing, as -> {});
  }

  CommitService(CommitOptions opts, CommitLookup lookup, EventSink events, ReplyTargets targets,
      String localAet, DiagnosisStore store, Consumer<AssociationReport> outbound, Timing timing,
      Consumer<Association> beforeSameReport) {
    super(UID.StorageCommitmentPushModel);
    this.beforeSameReport = beforeSameReport;
    this.timing = timing == null ? Timing.DEFAULT : timing;
    this.opts = opts;
    this.lookup = lookup;
    this.events = events == null ? EventSink.NOOP : events;
    this.targets = targets;
    this.localAet = localAet;
    this.store = store;
    this.outbound = outbound == null ? r -> {} : outbound;
  }

  /** 停止时等待回报的上限：{@code --commit-delay} 加 {@link Timing#stopExtra()}（默认 15 秒）。 */
  public Duration stopGrace() {
    return opts.delay().plus(timing.stopExtra());
  }

  public boolean hasPending() {
    return !pending.isEmpty();
  }

  /** 停止时到限仍未发出的回报：各记一条 {@code ok: false} 的 {@code commit_report}。 */
  public void abandonPending() {
    for (Job job : List.copyOf(pending)) {
      job.finish(false, modeName(job.as), null, "服务停止前未能发出回报", job.outcome);
    }
    abandoned.stop();
  }

  /** 是否还有回报关联在收尾（被放弃后保存诊断报告）。 */
  public boolean sending() {
    return sending.get() > 0;
  }

  public int requests() {
    return requests.get();
  }

  public int reportsFailed() {
    return reportsFailed.get();
  }

  @Override
  protected void onDimseRQ(Association as, PresentationContext pc, Dimse dimse, Attributes cmd, Attributes data)
      throws IOException {
    if (dimse != Dimse.N_ACTION_RQ) {
      throw new DicomServiceException(Status.UnrecognizedOperation);
    }
    String tx = data == null ? null : data.getString(Tag.TransactionUID);
    List<CommitItem> items = items(data);
    int status = Status.Success;
    String diagnosis = null;
    if (!INSTANCE_UID.equals(cmd.getString(Tag.RequestedSOPInstanceUID))) {
      status = Status.InvalidObjectInstance;
      diagnosis = "N-ACTION 的 Requested SOP Instance UID 应为 " + INSTANCE_UID + "，对方发的是 "
          + cmd.getString(Tag.RequestedSOPInstanceUID) + "；请对方检查存储承诺的实现";
    } else if (cmd.getInt(Tag.ActionTypeID, 0) != 1) {
      status = Status.NoSuchActionType;
      diagnosis = "N-ACTION 的 Action Type ID 应为 1（Request Storage Commitment），对方发的是 "
          + cmd.getInt(Tag.ActionTypeID, 0);
    } else if (tx == null || tx.isBlank()) {
      status = Status.MissingAttribute;
      diagnosis = "承诺请求缺少 Transaction UID，无法回报结果；请对方检查存储承诺的实现";
    } else if (data.getSequence(Tag.ReferencedSOPSequence) == null || items.isEmpty()) {
      status = Status.MissingAttribute;
      diagnosis = "承诺请求的 Referenced SOP Sequence 为空，没有要确认的影像";
    }
    requests.incrementAndGet();
    Map<String, Object> req = new LinkedHashMap<>();
    req.put("callingAet", as.getRemoteAET());
    req.put("transactionUid", tx);
    req.put("count", items.size());
    if (status != Status.Success) {
      req.put("status", hex(status));
      req.put("diagnosis", diagnosis);
    }
    events.emit(KnifeEvent.of("commit_request", req));
    as.tryWriteDimseRSP(pc, Commands.mkNActionRSP(cmd, status));
    if (status != Status.Success) {
      return;
    }
    var job = new Job(as, tx, items);
    pending.add(job);
    try {
      as.getDevice().execute(job::run);
    } catch (RuntimeException e) {
      job.finish(false, modeName(as), describe(as), "服务正在停止，无法处理承诺请求", null);
    }
  }

  /** 一个已接受的承诺请求：等待、判定、回报，事件只发一次。 */
  private final class Job {
    final Association as;
    final String tx;
    final List<CommitItem> items;
    final AtomicBoolean done = new AtomicBoolean();
    volatile CommitOutcome outcome;

    Job(Association as, String tx, List<CommitItem> items) {
      this.as = as;
      this.tx = tx;
      this.items = items;
    }

    void run() {
      try {
        if (!opts.delay().isZero()) {
          Thread.sleep(opts.delay().toMillis());
        }
        outcome = CommitEvaluator.evaluate(items, lookup, opts.faults());
        report();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        finish(false, modeName(as), describe(as), "服务停止前未能发出回报", outcome);
      } catch (RuntimeException e) {
        LOG.warn("处理承诺请求 {} 失败", tx, e);
        finish(false, modeName(as), describe(as), "处理承诺请求时出错：" + e.getMessage(), outcome);
      }
    }

    void report() throws InterruptedException {
      boolean open = as.isReadyForDataTransfer();
      if (opts.reply() == CommitOptions.ReplyMode.SAME && !open) {
        finish(false, "same", describe(as), "设备在收到承诺结果前已断开原关联，--commit-reply same 无法回报；"
            + "可改用 --commit-reply auto 或 new，并用 --commit-reply-to 等指定回报目标", outcome);
        return;
      }
      if (opts.reply() == CommitOptions.ReplyMode.NEW || !open) {
        reportOnNewAssociation();
        return;
      }
      beforeSameReport.accept(as);
      int eventType = outcome.failed().isEmpty() ? 1 : 2;
      CompletableFuture<Integer> status = new CompletableFuture<>();
      DimseRSPHandler handler = new DimseRSPHandler(as.nextMessageID()) {
        @Override
        public void onDimseRSP(Association a, Attributes cmd, Attributes data) {
          super.onDimseRSP(a, cmd, data);
          status.complete(cmd.getInt(Tag.Status, -1));
        }

        @Override
        public void onClose(Association a) {
          super.onClose(a);
          status.completeExceptionally(new IOException("设备在应答前断开了关联"));
        }
      };
      try {
        as.neventReport(UID.StorageCommitmentPushModel, INSTANCE_UID, eventType, eventInfo(tx, outcome), null,
            handler);
      } catch (IOException e) {
        if (opts.reply() == CommitOptions.ReplyMode.AUTO) {
          // 检查后、发送前设备断开：报告没有发出，按 auto 改为新开关联
          LOG.debug("原关联已不可用（{}），改为新开关联回报 {}", e.getMessage(), tx);
          reportOnNewAssociation();
          return;
        }
        finish(false, "same", describe(as), "在原关联上发送承诺结果失败：" + e.getMessage(), outcome);
        return;
      }
      // 已发出：超时或断开都只记失败，不再新开关联重发（设备可能已经收到）
      Duration limit = timing.reportResponse();
      try {
        int st = status.get(limit.toMillis(), TimeUnit.MILLISECONDS);
        if (st == Status.Success) {
          finish(true, "same", describe(as), null, outcome);
        } else {
          finish(false, "same", describe(as), "设备对 N-EVENT-REPORT 回了状态 " + hex(st)
              + "，没有接受承诺结果；请检查设备的存储承诺设置", outcome);
        }
      } catch (TimeoutException e) {
        finish(false, "same", describe(as), "设备没有应答 N-EVENT-REPORT（" + seconds(limit)
            + "）；设备可能不支持在原关联上接收承诺结果，可改用 --commit-reply new", outcome);
      } catch (ExecutionException e) {
        finish(false, "same", describe(as), "在原关联上发送承诺结果失败：" + e.getCause().getMessage(), outcome);
      }
    }

    void reportOnNewAssociation() throws InterruptedException {
      Socket s = as.getSocket();
      String host = s == null || s.getInetAddress() == null ? null : s.getInetAddress().getHostAddress();
      ReplyTargets.Target target = (targets == null ? new ReplyTargets(null, null, null) : targets)
          .resolve(as.getRemoteAET(), host);
      if (target.node() == null) {
        finish(false, "new", null, target.diagnosis(), outcome);
        return;
      }
      var sender = new ReportSender(localAet, store, r -> {
        if (!done.get()) {
          outbound.accept(r);
        }
      });
      ReportSender.SendResult r;
      sending.incrementAndGet();
      try {
        r = sender.send(target.node(), tx, outcome, abandoned);
      } finally {
        sending.decrementAndGet();
      }
      finish(r.ok(), "new", r.destination(), r.diagnosis(), outcome);
    }

    void finish(boolean ok, String mode, String destination, String diagnosis, CommitOutcome result) {
      if (!done.compareAndSet(false, true)) {
        return;
      }
      pending.remove(this);
      if (!ok) {
        reportsFailed.incrementAndGet();
      }
      events.emit(KnifeEvent.of("commit_report", reportData(tx, result, mode, destination, ok, diagnosis)));
    }
  }

  static Map<String, Object> reportData(String tx, CommitOutcome outcome, String mode, String destination,
      boolean ok, String diagnosis) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("transactionUid", tx);
    List<CommitFailure> failed = outcome == null ? List.of() : outcome.failed();
    m.put("succeeded", outcome == null ? 0 : outcome.succeeded().size());
    m.put("failed", failed.size());
    List<Map<String, Object>> failures = new ArrayList<>();
    for (CommitFailure f : CommitEvaluator.cappedFailures(failed)) {
      Map<String, Object> fm = new LinkedHashMap<>();
      fm.put("sopInstanceUid", f.sopInstanceUid());
      fm.put("sopClassUid", f.sopClassUid());
      fm.put("reason", hex(f.reason()));
      fm.put("reasonText", f.reasonText());
      failures.add(fm);
    }
    m.put("failures", failures);
    m.put("failuresTruncated", failed.size() > CommitEvaluator.MAX_FAILURES);
    m.put("mode", mode);
    m.put("destination", destination);
    m.put("ok", ok);
    if (diagnosis != null) {
      m.put("diagnosis", diagnosis);
    }
    return m;
  }

  /** N-ACTION 的 Action Information，与回报共用交易 UID、实例引用的编码。 */
  static Attributes actionInfo(String tx, List<CommitItem> items) {
    Attributes info = new Attributes();
    info.setString(Tag.TransactionUID, VR.UI, tx);
    if (!items.isEmpty()) {
      Sequence ok = info.newSequence(Tag.ReferencedSOPSequence, items.size());
      for (CommitItem i : items) {
        Attributes it = new Attributes(2);
        it.setString(Tag.ReferencedSOPClassUID, VR.UI, i.sopClassUid());
        it.setString(Tag.ReferencedSOPInstanceUID, VR.UI, i.sopInstanceUid());
        ok.add(it);
      }
    }
    return info;
  }

  /** N-EVENT-REPORT 的 Event Information：成功的列在 Referenced SOP Sequence，失败的列在 Failed SOP Sequence。 */
  public static Attributes eventInfo(String tx, CommitOutcome outcome) {
    Attributes info = actionInfo(tx, outcome.succeeded());
    if (!outcome.failed().isEmpty()) {
      Sequence bad = info.newSequence(Tag.FailedSOPSequence, outcome.failed().size());
      for (CommitFailure f : outcome.failed()) {
        Attributes it = new Attributes(3);
        it.setString(Tag.ReferencedSOPClassUID, VR.UI, f.sopClassUid());
        it.setString(Tag.ReferencedSOPInstanceUID, VR.UI, f.sopInstanceUid());
        it.setInt(Tag.FailureReason, VR.US, f.reason());
        bad.add(it);
      }
    }
    return info;
  }

  private static List<CommitItem> items(Attributes data) {
    Sequence seq = data == null ? null : data.getSequence(Tag.ReferencedSOPSequence);
    if (seq == null) {
      return List.of();
    }
    List<CommitItem> items = new ArrayList<>(seq.size());
    for (Attributes it : seq) {
      items.add(new CommitItem(it.getString(Tag.ReferencedSOPClassUID), it.getString(Tag.ReferencedSOPInstanceUID)));
    }
    return items;
  }

  private String modeName(Association as) {
    return switch (opts.reply()) {
      case SAME -> "same";
      case NEW -> "new";
      case AUTO -> as.isReadyForDataTransfer() ? "same" : "new";
    };
  }

  /** 原关联对方的 {@code AE@主机:端口}。 */
  static String describe(Association as) {
    Socket s = as.getSocket();
    String host = s == null || s.getInetAddress() == null ? "?" : s.getInetAddress().getHostAddress();
    return as.getRemoteAET() + "@" + host + ":" + (s == null ? "?" : s.getPort());
  }

  private static String seconds(Duration d) {
    return d.toMillis() % 1000 == 0 ? d.toSeconds() + " 秒" : d.toMillis() + " 毫秒";
  }

  static String hex(int status) {
    return String.format(Locale.ROOT, "0x%04X", status);
  }
}
