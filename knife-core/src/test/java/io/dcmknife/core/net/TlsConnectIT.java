package io.dcmknife.core.net;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.scu.EchoService;
import io.dcmknife.testing.TestScp;
import io.dcmknife.testing.TestTls;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class TlsConnectIT {
  @TempDir static Path certs;
  @TempDir Path home;
  static Path serverP12;
  static Path serverPem;
  static Path clientP12;
  static Path clientPem;

  @BeforeAll
  static void createCertificates() {
    serverP12 = TestTls.keypair(certs, "server", "pacs-test");
    serverPem = TestTls.exportPem(serverP12, certs.resolve("server.pem"));
    clientP12 = TestTls.keypair(certs, "client", "dcmknife-test");
    clientPem = TestTls.exportPem(clientP12, certs.resolve("client.pem"));
  }

  private static Node node(TestScp scp, boolean insecure) {
    return new Node(null, scp.aet(), "127.0.0.1", scp.port(), false, null, new Node.TlsConfig(true, insecure));
  }

  private EchoService.EchoResult echo(TlsMaterial tls, Node node) {
    try (var connector = new ScuConnector("SCU", Timeouts.defaults(), false, null, tls)) {
      return new EchoService().echo(connector, node);
    }
  }

  private Path trusting() throws Exception {
    Path dir = home.resolve("tls");
    Files.createDirectories(dir.resolve("ca"));
    Files.copy(serverPem, dir.resolve("ca/hospital-ca.pem"));
    return dir;
  }

  @Test
  void trustedServerCertificateConnectsAndIsReported() throws Exception {
    try (var scp = TestScp.startTls("PACS", serverP12, null)) {
      var r = echo(TlsMaterial.load(trusting()), node(scp, false));
      assertThat(r.ok()).as(String.valueOf(r.error())).isTrue();
      var tls = r.report().tls();
      assertThat(tls.protocol()).startsWith("TLSv1.");
      assertThat(tls.cipherSuite()).isNotBlank();
      assertThat(tls.peerSubject()).contains("CN=pacs-test");
      assertThat(tls.insecure()).isFalse();
    }
  }

  @Test
  void untrustedCertificateIsExplainedAndPresentedCertificateRecorded() {
    try (var scp = TestScp.startTls("PACS", serverP12, null)) {
      var r = echo(TlsMaterial.load(home.resolve("tls")), node(scp, false));
      assertThat(r.ok()).isFalse();
      assertThat(r.error().code()).isEqualTo("TLS_UNTRUSTED_CERTIFICATE");
      assertThat(r.report().tls().peerSubject()).contains("CN=pacs-test");
      assertThat(r.report().tls().protocol()).isNull();

      var insecure = echo(TlsMaterial.load(home.resolve("tls")), node(scp, true));
      assertThat(insecure.ok()).as(String.valueOf(insecure.error())).isTrue();
      assertThat(insecure.report().tls().insecure()).isTrue();
    }
  }

  @Test
  void clientCertificateRequiredByPeer() throws Exception {
    Path dir = trusting();
    try (var scp = TestScp.startTls("PACS", serverP12, TestTls.certificate(clientPem))) {
      var missing = echo(TlsMaterial.load(dir), node(scp, false));
      assertThat(missing.ok()).isFalse();
      assertThat(missing.error().code()).as(missing.error().message()).isEqualTo("TLS_CLIENT_CERT_REQUIRED");

      Files.copy(clientP12, dir.resolve("client.p12"));
      var ok = echo(TlsMaterial.load(dir, TestTls.PASSWORD), node(scp, false));
      assertThat(ok.ok()).as(String.valueOf(ok.error())).isTrue();
    }
  }

  @Test
  void tlsToPlainPortFailsHandshake() {
    try (var scp = TestScp.start("PACS").withEcho()) {
      var r = echo(TlsMaterial.jdkDefaults(), node(scp, false));
      assertThat(r.ok()).isFalse();
      assertThat(r.error().code()).isEqualTo("TLS_HANDSHAKE_FAILED");
      assertThat(r.report().tls()).isNotNull();
    }
  }

  /** 明文端口读到 TLS 数据后可能直接重置连接，本机收到的是 SocketException 而不是 SSLException。 */
  @Test
  void resetDuringHandshakeIsHandshakeFailure() throws Exception {
    try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      var peer = new Thread(() -> {
        try (var socket = server.accept()) {
          socket.getInputStream().read();
          socket.setSoLinger(true, 0);
        } catch (IOException e) {
          // 测试结束时关闭
        }
      });
      peer.setDaemon(true);
      peer.start();
      var r = echo(TlsMaterial.jdkDefaults(), new Node(null, "PACS", "127.0.0.1", server.getLocalPort(), false, null,
          new Node.TlsConfig(true, false)));
      assertThat(r.ok()).isFalse();
      assertThat(r.error().code()).as(r.error().message()).isEqualTo("TLS_HANDSHAKE_FAILED");
    }
  }
}
