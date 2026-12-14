package io.dcmknife.testing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.dcm4che3.net.ApplicationEntity;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.AssociationHandler;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.AAssociateAC;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.UserIdentityAC;
import org.dcm4che3.net.service.BasicCEchoSCP;
import org.dcm4che3.net.service.DicomService;
import org.dcm4che3.net.service.DicomServiceRegistry;

/** 测试用的进程内 SCP，绑定在 127.0.0.1 的空闲端口上，接受任意 SOP 类和传输语法。 */
public final class TestScp implements AutoCloseable {
  private final Device device = new Device("test-scp");
  private final ApplicationEntity ae;
  private final Connection conn = new Connection();
  private final DicomServiceRegistry registry = new DicomServiceRegistry();
  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final ScheduledExecutorService scheduled = Executors.newSingleThreadScheduledExecutor();
  private final Set<String> rejectedCallingAes = java.util.concurrent.ConcurrentHashMap.newKeySet();

  private TestScp(String aet, TransferCapability... capabilities) {
    ae = new ApplicationEntity(aet);
    ae.setAssociationAcceptor(true);
    for (TransferCapability capability : capabilities) {
      ae.addTransferCapability(capability);
    }
    conn.setHostname("127.0.0.1");
    conn.setPort(freePort());
    device.addConnection(conn);
    device.addApplicationEntity(ae);
    ae.addConnection(conn);
    device.setDimseRQHandler(registry);
    device.setExecutor(executor);
    device.setScheduledExecutor(scheduled);
    device.setAssociationHandler(new AssociationHandler() {
      @Override
      protected AAssociateAC makeAAssociateAC(Association as, AAssociateRQ rq, UserIdentityAC uid)
          throws IOException {
        if (rejectedCallingAes.contains(rq.getCallingAET())) {
          throw new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_PERMANENT,
              AAssociateRJ.SOURCE_SERVICE_USER, AAssociateRJ.REASON_CALLING_AET_NOT_RECOGNIZED);
        }
        return super.makeAAssociateAC(as, rq, uid);
      }
    });
  }

  public static TestScp start(String aet) {
    return start(aet, new TransferCapability(null, "*", TransferCapability.Role.SCP, "*"));
  }

  public static TestScp start(String aet, TransferCapability... capabilities) {
    var scp = new TestScp(aet, capabilities);
    try {
      scp.device.bindConnections();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
    return scp;
  }

  /**
   * 启动只接受 TLS 的 SCP，接受任意 SOP 类并提供 C-ECHO。
   *
   * @param serverP12 服务端证书（PKCS#12，密码 {@link TestTls#PASSWORD}）
   * @param trusted 校验客户端证书时信任的证书；为 null 时不要求客户端证书
   */
  public static TestScp startTls(String aet, Path serverP12, java.security.cert.X509Certificate trusted) {
    var scp = new TestScp(aet, new TransferCapability(null, "*", TransferCapability.Role.SCP, "*"));
    try {
      scp.device.setKeyManager(TestTls.keyManager(serverP12));
      scp.device.setTrustManager(TestTls.trustManager(trusted));
      scp.conn.setTlsCipherSuites(javax.net.ssl.SSLContext.getDefault().getDefaultSSLParameters().getCipherSuites());
      scp.conn.setTlsProtocols("TLSv1.3", "TLSv1.2");
      scp.conn.setTlsNeedClientAuth(trusted != null);
      scp.device.bindConnections();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
    return scp.withEcho();
  }

  public TestScp withEcho() {
    registry.addDicomService(new BasicCEchoSCP());
    return this;
  }

  public TestScp withService(DicomService service) {
    registry.addDicomService(service);
    return this;
  }

  public TestScp rejectCallingAe(String... aets) {
    rejectedCallingAes.addAll(Set.of(aets));
    return this;
  }

  public int port() {
    return conn.getPort();
  }

  public String aet() {
    return ae.getAETitle();
  }

  /** 找一个当前没人监听的本机端口。 */
  public static int freePort() {
    try (var s = new ServerSocket(0)) {
      s.setReuseAddress(true);
      return s.getLocalPort();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public void close() {
    device.unbindConnections();
    executor.shutdownNow();
    scheduled.shutdownNow();
  }
}
