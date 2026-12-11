package io.dcmknife.core.scp;

import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.diag.InboundReportMonitor;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.net.BindException;
import java.net.ServerSocket;
import java.security.GeneralSecurityException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.ApplicationEntity;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.AssociationMonitor;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.PDVInputStream;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCEchoSCP;
import org.dcm4che3.net.service.BasicCStoreSCP;
import org.dcm4che3.net.service.DicomServiceException;
import org.dcm4che3.net.service.DicomServiceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 模拟 PACS 收图的 Storage SCP。收到的影像按患者/检查/序列分目录存放；每个关联生成诊断报告并发出
 * {@code association} 事件；可以固定返回某个失败状态，用来模拟对方出错。
 */
public final class StorageScp implements Startable {
  private static final Logger LOG = LoggerFactory.getLogger(StorageScp.class);
  static final long STOP_GRACE_MS = 3_000;

  private final StorageScpOptions opts;
  private final EventSink events;
  private final DiagnosisStore store;
  private final ReceivedFileWriter writer;
  private final Device device = new Device("dcmknife-storescp");
  private final ApplicationEntity ae;
  private final Connection conn = new Connection();
  private final AtomicInteger associations = new AtomicInteger();
  private final AtomicInteger filesStored = new AtomicInteger();
  private final AtomicInteger failures = new AtomicInteger();
  /** 已接受、尚未关闭（报告还没生成）的关联数。 */
  private final AtomicInteger pendingReports = new AtomicInteger();
  private ExecutorService executor;
  private ScheduledExecutorService scheduled;
  private long startNanos;
  private int port;

  public StorageScp(StorageScpOptions opts, EventSink events, DiagnosisStore store) {
    this.opts = opts;
    this.events = events;
    this.store = store;
    this.writer = new ReceivedFileWriter(opts.dir());
    ae = new ApplicationEntity(opts.aet());
    ae.setAssociationAcceptor(true);
    if (!opts.acceptCallingAets().isEmpty()) {
      ae.setAcceptedCallingAETitles(opts.acceptCallingAets().toArray(String[]::new));
    }
    String[] tss = opts.transferSyntaxes().isEmpty() ? new String[] {"*"}
        : opts.transferSyntaxes().toArray(String[]::new);
    if (opts.sopClasses().isEmpty()) {
      ae.addTransferCapability(new TransferCapability(null, "*", TransferCapability.Role.SCP, tss));
    } else {
      for (String cuid : opts.sopClasses()) {
        ae.addTransferCapability(new TransferCapability(null, cuid, TransferCapability.Role.SCP, tss));
      }
    }
    ae.addTransferCapability(new TransferCapability(null, org.dcm4che3.data.UID.Verification,
        TransferCapability.Role.SCP, "*"));
    device.addConnection(conn);
    device.addApplicationEntity(ae);
    ae.addConnection(conn);
    var registry = new DicomServiceRegistry();
    registry.addDicomService(new BasicCEchoSCP());
    registry.addDicomService(new StoreService());
    device.setDimseRQHandler(registry);
    device.setAssociationMonitor(new CountingMonitor(new InboundReportMonitor(this::onReport), pendingReports));
  }

  /** 实际监听的端口（选项为 0 时由系统分配）。 */
  public int port() {
    return port;
  }

  @Override
  public void start() {
    port = opts.port() == 0 ? freePort() : opts.port();
    conn.setHostname(opts.bindHost());
    conn.setPort(port);
    executor = Executors.newCachedThreadPool(r -> daemon(r, "dcmknife-storescp"));
    scheduled = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "dcmknife-storescp-timer"));
    device.setExecutor(executor);
    device.setScheduledExecutor(scheduled);
    try {
      device.bindConnections();
    } catch (IOException | GeneralSecurityException e) {
      stopExecutors();
      if (isAddressInUse(e)) {
        throw new KnifeException(ErrorCode.PORT_IN_USE, opts.bindHost() + ":" + port, e);
      }
      throw new KnifeException(ErrorCode.IO_ERROR,
          "无法监听 " + opts.bindHost() + ":" + port + "：" + e.getMessage(), e);
    }
    startNanos = System.nanoTime();
    events.emit(KnifeEvent.of("scp_started", data("aet", opts.aet(), "host", opts.bindHost(), "port", port,
        "dir", opts.dir().toString())));
  }

  /** 停止监听；正在进行的关联最多再等 {@value #STOP_GRACE_MS} 毫秒，以便收尾并保存诊断报告。 */
  @Override
  public void stop() {
    device.unbindConnections();
    long deadline = System.nanoTime() + STOP_GRACE_MS * 1_000_000L;
    while (pendingReports.get() > 0 && System.nanoTime() < deadline) {
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    stopExecutors();
  }

  @Override
  public ScpSummary summary() {
    long ms = startNanos == 0 ? 0 : (System.nanoTime() - startNanos) / 1_000_000;
    return new ScpSummary(opts.aet(), port, associations.get(), filesStored.get(), failures.get(), ms, null, null);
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

  private final class StoreService extends BasicCStoreSCP {
    StoreService() {
      super("*");
    }

    @Override
    protected void store(Association as, PresentationContext pc, Attributes rq, PDVInputStream data,
        Attributes rsp) throws IOException {
      String cuid = rq.getString(Tag.AffectedSOPClassUID);
      String iuid = rq.getString(Tag.AffectedSOPInstanceUID);
      String ts = pc.getTransferSyntax();
      if (opts.respondStatus() != null) {
        data.skipAll();
        rsp.setInt(Tag.Status, VR.US, opts.respondStatus());
        StatusInfo info = StatusExplainer.explain(opts.respondStatus());
        failed(iuid, info);
        return;
      }
      try {
        Attributes ds = data.readDataset(ts);
        Attributes fmi = as.createFileMetaInformation(iuid, cuid, ts);
        String patientId = ds.getString(Tag.PatientID);
        var written = writer.write(fmi, ds, patientId, ds.getString(Tag.StudyInstanceUID),
            ds.getString(Tag.SeriesInstanceUID), iuid);
        filesStored.incrementAndGet();
        events.emit(KnifeEvent.of("file_stored", data("path", written.path().toString(),
            "sopClassUid", cuid, "sopInstanceUid", iuid, "transferSyntaxUid", ts,
            "callingAet", as.getCallingAET(), "patientId", patientId, "duplicate", written.duplicate())));
      } catch (IOException | RuntimeException e) {
        LOG.warn("保存 {} 失败", iuid, e);
        failed(iuid, StatusExplainer.explain(Status.ProcessingFailure));
        throw new DicomServiceException(Status.ProcessingFailure, e);
      }
    }

    private void failed(String iuid, StatusInfo info) {
      failures.incrementAndGet();
      events.emit(KnifeEvent.of("store_failed", data("sopInstanceUid", iuid, "status", info.hex(),
          "messageZh", info.messageZh())));
    }
  }

  private void stopExecutors() {
    if (executor != null) {
      executor.shutdownNow();
    }
    if (scheduled != null) {
      scheduled.shutdownNow();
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
      String msg = String.valueOf(c.getMessage()).toLowerCase(java.util.Locale.ROOT);
      if (c instanceof BindException || msg.contains("address already in use")
          || msg.contains("address in use")) {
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

  static Map<String, Object> data(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }
}
