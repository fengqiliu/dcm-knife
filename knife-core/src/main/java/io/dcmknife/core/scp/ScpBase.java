package io.dcmknife.core.scp;

import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.diag.InboundReportMonitor;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.net.BindException;
import java.net.ServerSocket;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.ApplicationEntity;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.AssociationHandler;
import org.dcm4che3.net.AssociationMonitor;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.AAssociateAC;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.pdu.UserIdentityAC;
import org.dcm4che3.net.service.BasicCEchoSCP;
import org.dcm4che3.net.service.DicomServiceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 服务端的公共部分：Device/AE/Connection 的搭建、监听与停止、端口占用判断、诊断报告（{@code association} 事件）
 * 和计数。子类注册自己的 DICOM 服务和传输能力。
 */
public abstract class ScpBase implements Startable {
  private static final Logger LOG = LoggerFactory.getLogger(ScpBase.class);
  static final long STOP_GRACE_MS = 3_000;

  protected final EventSink events;
  protected final ApplicationEntity ae;
  protected final DicomServiceRegistry registry = new DicomServiceRegistry();
  private final DiagnosisStore store;
  private final String bindHost;
  private final int requestedPort;
  private final Device device;
  private final Connection conn = new Connection();
  private final AtomicInteger associations = new AtomicInteger();
  private final AtomicInteger filesStored = new AtomicInteger();
  private final AtomicInteger failures = new AtomicInteger();
  /** 已接受、尚未关闭（报告还没生成）的关联数。 */
  private final AtomicInteger pendingReports = new AtomicInteger();
  /** 即使传输能力中有 "*" 也要拒绝的 SOP 类（例如关闭的存储承诺）。 */
  private final Set<String> refusedSopClasses = ConcurrentHashMap.newKeySet();
  private ExecutorService executor;
  private ScheduledExecutorService scheduled;
  private long startNanos;
  private int port;

  protected ScpBase(String deviceName, String aet, String bindHost, int port, Set<String> acceptCallingAets,
      EventSink events, DiagnosisStore store) {
    this.events = events;
    this.store = store;
    this.bindHost = bindHost == null ? "0.0.0.0" : bindHost;
    this.requestedPort = port;
    device = new Device(deviceName);
    ae = new ApplicationEntity(aet);
    ae.setAssociationAcceptor(true);
    if (acceptCallingAets != null && !acceptCallingAets.isEmpty()) {
      ae.setAcceptedCallingAETitles(acceptCallingAets.toArray(String[]::new));
    }
    ae.addTransferCapability(new TransferCapability(null, UID.Verification, TransferCapability.Role.SCP, "*"));
    device.addConnection(conn);
    device.addApplicationEntity(ae);
    ae.addConnection(conn);
    registry.addDicomService(new BasicCEchoSCP());
    device.setDimseRQHandler(registry);
    device.setAssociationHandler(new RefusingHandler(refusedSopClasses));
    device.setAssociationMonitor(new CountingMonitor(new InboundReportMonitor(this::onReport), pendingReports));
  }

  /** 实际监听的端口（请求 0 时由系统分配）。 */
  public int port() {
    return port;
  }

  /** {@code scp_started} 事件中除 aet、host、port 外的字段。 */
  protected abstract Map<String, Object> startedData();

  @Override
  public void start() {
    port = requestedPort == 0 ? freePort() : requestedPort;
    conn.setHostname(bindHost);
    conn.setPort(port);
    executor = Executors.newCachedThreadPool(r -> daemon(r, device.getDeviceName()));
    scheduled = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, device.getDeviceName() + "-timer"));
    device.setExecutor(executor);
    device.setScheduledExecutor(scheduled);
    try {
      device.bindConnections();
    } catch (IOException | GeneralSecurityException e) {
      stopExecutors();
      if (isAddressInUse(e)) {
        throw new KnifeException(ErrorCode.PORT_IN_USE, bindHost + ":" + port, e);
      }
      throw new KnifeException(ErrorCode.IO_ERROR, "无法监听 " + bindHost + ":" + port + "：" + e.getMessage(), e);
    }
    startNanos = System.nanoTime();
    Map<String, Object> data = data("aet", ae.getAETitle(), "host", bindHost, "port", port);
    data.putAll(startedData());
    events.emit(KnifeEvent.of("scp_started", data));
  }

  /**
   * 停止监听；先等已接受的后台工作（如存储承诺回报）做完，最多 {@link #pendingWorkGrace()}，到限仍未做完的交给
   * {@link #abandonPendingWork()}；再等正在进行的关联最多 {@value #STOP_GRACE_MS} 毫秒，以便收尾并保存诊断报告。
   */
  @Override
  public void stop() {
    device.unbindConnections();
    long workDeadline = System.nanoTime() + pendingWorkGrace().toNanos();
    while (hasPendingWork() && System.nanoTime() < workDeadline && pause()) {
      // 等待后台工作
    }
    if (hasPendingWork()) {
      abandonPendingWork();
    }
    long deadline = System.nanoTime() + STOP_GRACE_MS * 1_000_000L;
    while ((pendingReports.get() > 0 || hasClosingWork()) && System.nanoTime() < deadline && pause()) {
      // 等待关联收尾
    }
    stopExecutors();
  }

  private static boolean pause() {
    try {
      Thread.sleep(20);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** 停止时等待后台工作的上限；默认与等待关联收尾相同。 */
  protected Duration pendingWorkGrace() {
    return Duration.ofMillis(STOP_GRACE_MS);
  }

  /** 是否还有已接受、尚未做完的后台工作。 */
  protected boolean hasPendingWork() {
    return false;
  }

  /** 被放弃的后台工作是否还在收尾（如中止关联后保存诊断报告）；停止时与关联收尾一起等待。 */
  protected boolean hasClosingWork() {
    return false;
  }

  /** 停止时到限仍未做完的后台工作：记录为失败。之后线程池会被关闭。 */
  protected void abandonPendingWork() {}

  /** 本机为本服务发起的关联（如存储承诺回报）：发出 {@code outbound: true} 的 {@code association} 事件，不计入关联数。 */
  protected void onOutboundReport(AssociationReport report) {
    Map<String, Object> d = data("report", report);
    d.put("outbound", true);
    events.emit(KnifeEvent.of("association", d));
  }

  @Override
  public ScpSummary summary() {
    long ms = startNanos == 0 ? 0 : (System.nanoTime() - startNanos) / 1_000_000;
    return new ScpSummary(ae.getAETitle(), port, associations.get(), filesStored.get(), failures.get(), ms, null,
        null);
  }

  /** 拒绝该 SOP 类的表示上下文（结果为 abstract syntax not supported），即使传输能力中有 "*"。 */
  protected void refuseSopClass(String cuid) {
    refusedSopClasses.add(cuid);
  }

  protected void countFileStored() {
    filesStored.incrementAndGet();
  }

  protected void countFailure() {
    failures.incrementAndGet();
  }

  private void onReport(AssociationReport report) {
    associations.incrementAndGet();
    if (store != null) {
      try {
        store.save(report);
      } catch (RuntimeException e) {
        LOG.warn("保存诊断报告失败：{}", e.getMessage());
      }
    }
    events.emit(KnifeEvent.of("association", data("report", report)));
  }

  private void stopExecutors() {
    if (executor != null) {
      executor.shutdownNow();
    }
    if (scheduled != null) {
      scheduled.shutdownNow();
    }
  }

  /** 按正常规则协商后，把被拒绝 SOP 类的表示上下文改为不支持。 */
  static final class RefusingHandler extends AssociationHandler {
    private final Set<String> refused;

    RefusingHandler(Set<String> refused) {
      this.refused = refused;
    }

    @Override
    protected AAssociateAC makeAAssociateAC(Association as, AAssociateRQ rq, UserIdentityAC userIdentity)
        throws IOException {
      AAssociateAC ac = super.makeAAssociateAC(as, rq, userIdentity);
      if (refused.isEmpty()) {
        return ac;
      }
      for (PresentationContext rqpc : rq.getPresentationContexts()) {
        if (!refused.contains(rqpc.getAbstractSyntax())) {
          continue;
        }
        PresentationContext acpc = ac.getPresentationContext(rqpc.getPCID());
        if (acpc != null) {
          ac.removePresentationContext(acpc);
        }
        ac.addPresentationContext(new PresentationContext(rqpc.getPCID(),
            PresentationContext.ABSTRACT_SYNTAX_NOT_SUPPORTED, rqpc.getTransferSyntax()));
      }
      return ac;
    }
  }

  /** 记录已接受、尚未生成报告的关联数，供停止时等待收尾。 */
  static final class CountingMonitor implements AssociationMonitor {
    private final AssociationMonitor delegate;
    private final AtomicInteger pending;

    CountingMonitor(AssociationMonitor delegate, AtomicInteger pending) {
      this.delegate = delegate;
      this.pending = pending;
    }

    @Override
    public void onAssociationEstablished(Association as) {
      delegate.onAssociationEstablished(as);
    }

    @Override
    public void onAssociationAccepted(Association as) {
      pending.incrementAndGet();
      delegate.onAssociationAccepted(as);
      // 监听器按注册顺序调用：报告生成之后再减计数
      as.addAssociationListener(closed -> pending.decrementAndGet());
    }

    @Override
    public void onAssociationRejected(Association as, AAssociateRJ rj) {
      delegate.onAssociationRejected(as, rj);
    }

    @Override
    public void onAssociationFailed(Association as, Throwable e) {
      delegate.onAssociationFailed(as, e);
    }
  }

  static boolean isAddressInUse(Throwable t) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      String msg = String.valueOf(c.getMessage()).toLowerCase(Locale.ROOT);
      if (c instanceof BindException || msg.contains("address already in use") || msg.contains("address in use")) {
        return true;
      }
    }
    return false;
  }

  static int freePort() {
    try (var s = new ServerSocket(0)) {
      return s.getLocalPort();
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法分配空闲端口：" + e.getMessage(), e);
    }
  }

  private static Thread daemon(Runnable r, String name) {
    Thread t = new Thread(r, name);
    t.setDaemon(true);
    return t;
  }

  protected static Map<String, Object> data(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }
}
