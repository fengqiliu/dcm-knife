package io.dcmknife.core.net;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.AssociationReport.Endpoint;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.diag.PduLogCapture;
import io.dcmknife.core.diag.ReportBuilder;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import org.dcm4che3.net.ApplicationEntity;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.DicomService;
import org.dcm4che3.net.service.DicomServiceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 发起关联的一端。每个 connector 有自己的 {@code Device("dcmknife-scu")}；建立关联时同步生成诊断报告。
 *
 * <p>dcm4che 不单独暴露 TCP 连接完成的时刻，所以报告中的 connectMs 为空，negotiateMs 包含建立 TCP 连接的时间。
 */
public final class ScuConnector implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(ScuConnector.class);

  private final String callingAet;
  private final boolean verbose;
  private final DiagnosisStore store;
  private final Device device = new Device("dcmknife-scu");
  private final ApplicationEntity ae;
  private final Connection local = new Connection();
  private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "dcmknife-scu");
    t.setDaemon(true);
    return t;
  });
  private final ScheduledExecutorService scheduled = Executors.newSingleThreadScheduledExecutor(r -> {
    Thread t = new Thread(r, "dcmknife-scu-timer");
    t.setDaemon(true);
    return t;
  });
  private DicomServiceRegistry registry;
  private TlsMaterial tlsMaterial;
  private TlsMaterial.RecordingTrustManager trust;
  private Connection tlsLocal;

  /**
   * TLS 证书材料在第一次连接 TLS 节点时从 {@code store} 所在便携目录的 {@code config/tls} 读取；没有 {@code store}
   * 时只信任 JDK 根证书。
   */
  public ScuConnector(String callingAet, Timeouts t, boolean verbose, DiagnosisStore store) {
    this(callingAet, t, verbose, store, null);
  }

  /** @param tls TLS 证书材料，null 时按 {@code store} 所在便携目录读取 */
  public ScuConnector(String callingAet, Timeouts t, boolean verbose, DiagnosisStore store, TlsMaterial tls) {
    this.tlsMaterial = tls;
    this.callingAet = callingAet;
    this.verbose = verbose;
    this.store = store;
    ae = new ApplicationEntity(callingAet);
    ae.setAssociationInitiator(true);
    local.setConnectTimeout(t.connectMs());
    local.setAcceptTimeout(t.associateMs());
    local.setResponseTimeout(t.responseMs());
    local.setRetrieveTimeout(t.retrieveMs());
    local.setReleaseTimeout(t.releaseMs());
    device.addConnection(local);
    device.addApplicationEntity(ae);
    ae.addConnection(local);
    device.setExecutor(executor);
    device.setScheduledExecutor(scheduled);
  }

  public String callingAet() {
    return callingAet;
  }

  /** 诊断报告的保存位置，没有时为 null。 */
  public DiagnosisStore diagnosisStore() {
    return store;
  }

  public ApplicationEntity applicationEntity() {
    return ae;
  }

  /** 在本端关联上提供服务，例如 C-GET 时接收对方发来的 C-STORE。 */
  public synchronized void registerScpService(DicomService service) {
    if (registry == null) {
      registry = new DicomServiceRegistry();
      device.setDimseRQHandler(registry);
    }
    registry.addDicomService(service);
  }

  /**
   * 建立关联。失败时（连接失败、被拒、没有任何表示上下文被接受）保存诊断报告并抛出 {@link AssociationFailure}。
   */
  public Connected connect(Node remote, AAssociateRQ rq) throws AssociationFailure {
    return connect(remote, rq, StopSignal.NEVER);
  }

  /**
   * 与 {@link #connect(Node, AAssociateRQ)} 相同，但 {@code stop} 被触发时不再等待连接和关联协商，立即以
   * {@code STOPPED} 失败；之后才建立的关联会被中止。
   */
  public Connected connect(Node remote, AAssociateRQ rq, StopSignal stop) throws AssociationFailure {
    rq.setCallingAET(callingAet);
    rq.setCalledAET(remote.aet());
    ReportBuilder report = ReportBuilder.outbound(new Endpoint(callingAet, null, null),
        new Endpoint(remote.aet(), remote.host(), remote.port()), rq);
    PduLogCapture capture = verbose ? PduLogCapture.start(callingAet + "->" + remote.aet() + "(") : null;
    Connection remoteConn = new Connection();
    remoteConn.setHostname(remote.host());
    remoteConn.setPort(remote.port());
    boolean tls = remote.tls().enabled();
    Connection from = local;
    if (tls) {
      try {
        from = tlsLocal(remote.tls().insecure());
      } catch (KnifeException e) {
        report.failed(e.toError());
        throw new AssociationFailure(finishReport(report, capture, store), report.error(), e);
      }
      remoteConn.setTlsCipherSuites(from.getTlsCipherSuites());
      remoteConn.setTlsProtocols(TlsMaterial.PROTOCOLS);
    }
    Association as;
    try {
      as = stop == StopSignal.NEVER ? ae.connect(from, remoteConn, rq) : connectStoppable(from, remoteConn, rq, stop);
    } catch (Stopped e) {
      if (tls) report.tls(tlsInfo(null));
      report.failed(ErrorCode.STOPPED.toError("建立关联时按要求停止"));
      throw new AssociationFailure(finishReport(report, capture, store), report.error(), null);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      if (tls) report.tls(tlsInfo(null));
      throw fail(report, capture, e);
    } catch (Exception e) {
      if (!tls) {
        throw fail(report, capture, e);
      }
      report.tls(tlsInfo(null));
      report.failed(e);
      boolean peerClosed = ErrorCode.PEER_CLOSED.name().equals(report.error().code());
      if (peerClosed && duringHandshake(e)) {
        // 明文端口收到 TLS 数据后可能直接重置连接，这时得到的是 SocketException 而不是 SSLException。
        report.failed(ErrorCode.TLS_HANDSHAKE_FAILED.toError("对方在 TLS 握手完成前断开连接"));
      } else if (peerClosed && trust.lastChain() != null) {
        // TLS 1.3 下对方在握手完成后才校验客户端证书，不认可时直接断开，本机只看到连接被关闭。
        report.failed(ErrorCode.TLS_CLIENT_CERT_REQUIRED.toError("TLS 握手后对方立即断开连接，"
            + (tlsMaterial.keyManager() == null ? "本机没有配置客户端证书" : "对方可能不认可本机的客户端证书")));
      }
      throw new AssociationFailure(finishReport(report, capture, store), report.error(), e);
    }
    if (tls) report.tls(tlsInfo(as.getSocket() instanceof SSLSocket s ? s.getSession() : null));
    report.negotiated(as.getAAssociateAC());
    boolean anyAccepted = as.getAAssociateAC().getPresentationContexts().stream()
        .anyMatch(PresentationContext::isAccepted);
    if (!anyAccepted) {
      var error = ErrorCode.NO_ACCEPTED_PRESENTATION_CONTEXT.toError(null);
      report.failed(error);
      var connected = new Connected(as, report, capture, store);
      AssociationReport finished = connected.finish();
      throw new AssociationFailure(finished, error, null);
    }
    return new Connected(as, report, capture, store);
  }

  /** 异常是否在 TLS 握手中抛出。复用会话时对方不再出示证书，所以不能只看有没有收到证书。 */
  private static boolean duringHandshake(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      for (StackTraceElement frame : t.getStackTrace()) {
        if (frame.getMethodName().equals("startHandshake")) {
          return true;
        }
      }
    }
    return false;
  }

  /** 停止信号先于关联建立到达。 */
  private static final class Stopped extends Exception {
    Stopped() {
      super(null, null, false, false);
    }
  }

  /** 在执行线程上建立关联，调用方等待结果或停止信号，先到者为准；停止后才建立的关联立即中止。 */
  private Association connectStoppable(Connection from, Connection remoteConn, AAssociateRQ rq, StopSignal stop)
      throws Exception {
    if (stop.stopped()) {
      throw new Stopped();
    }
    var result = new CompletableFuture<Association>();
    executor.execute(() -> {
      try {
        Association as = ae.connect(from, remoteConn, rq);
        if (!result.complete(as)) {
          as.abort();
        }
      } catch (Throwable e) {
        result.completeExceptionally(e);
      }
    });
    Runnable detach = stop.onStop(() -> result.completeExceptionally(new Stopped()));
    try {
      return result.get();
    } catch (ExecutionException e) {
      if (e.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw e;
    } finally {
      detach.run();
    }
  }

  /** TLS 用的本地连接：第一次使用时读取证书材料并创建，之后复用。 */
  private synchronized Connection tlsLocal(boolean insecure) {
    if (tlsLocal == null) {
      if (tlsMaterial == null) {
        tlsMaterial = store == null ? TlsMaterial.jdkDefaults()
            : TlsMaterial.load(store.paths().config().resolve("tls"));
      }
      trust = tlsMaterial.recordingTrustManager();
      device.setTrustManager(trust);
      if (tlsMaterial.keyManager() != null) {
        device.setKeyManager(tlsMaterial.keyManager());
      }
      Connection c = new Connection();
      c.setConnectTimeout(local.getConnectTimeout());
      c.setAcceptTimeout(local.getAcceptTimeout());
      c.setResponseTimeout(local.getResponseTimeout());
      c.setRetrieveTimeout(local.getRetrieveTimeout());
      c.setReleaseTimeout(local.getReleaseTimeout());
      try {
        c.setTlsCipherSuites(SSLContext.getDefault().getDefaultSSLParameters().getCipherSuites());
      } catch (GeneralSecurityException e) {
        throw new KnifeException(ErrorCode.INTERNAL_ERROR, "无法初始化 TLS：" + e.getMessage(), e);
      }
      c.setTlsProtocols(TlsMaterial.PROTOCOLS);
      device.addConnection(c);
      ae.addConnection(c);
      tlsLocal = c;
    }
    trust.insecure(insecure);
    return tlsLocal;
  }

  /** 本次 TLS 连接的信息；{@code session} 为 null 时（握手失败）只记录对方出示过的证书。 */
  private AssociationReport.TlsInfo tlsInfo(SSLSession session) {
    X509Certificate peer = null;
    if (session != null) {
      try {
        if (session.getPeerCertificates()[0] instanceof X509Certificate x) peer = x;
      } catch (SSLPeerUnverifiedException e) {
        // 没有对方证书
      }
    }
    if (peer == null && trust != null && trust.lastChain() != null && trust.lastChain().length > 0) {
      peer = trust.lastChain()[0];
    }
    return new AssociationReport.TlsInfo(
        session == null ? null : session.getProtocol(),
        session == null ? null : session.getCipherSuite(),
        peer == null ? null : peer.getSubjectX500Principal().getName(),
        peer == null ? null : peer.getIssuerX500Principal().getName(),
        peer == null ? null : peer.getNotAfter().toInstant().toString(),
        trust != null && trust.insecure());
  }

  private AssociationFailure fail(ReportBuilder report, PduLogCapture capture, Exception e) {
    report.failed(e);
    AssociationReport finished = finishReport(report, capture, store);
    return new AssociationFailure(finished, report.error(), e);
  }

  static AssociationReport finishReport(ReportBuilder report, PduLogCapture capture, DiagnosisStore store) {
    if (capture != null) {
      report.pduLog(capture.stop());
    }
    AssociationReport built = report.build();
    if (store != null) {
      try {
        store.save(built);
      } catch (RuntimeException e) {
        LOG.warn("保存诊断报告失败：{}", e.getMessage());
      }
    }
    return built;
  }

  @Override
  public void close() {
    executor.shutdownNow();
    scheduled.shutdownNow();
  }
}
