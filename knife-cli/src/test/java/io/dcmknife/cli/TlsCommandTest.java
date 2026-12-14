package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestScp;
import io.dcmknife.testing.TestTls;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TlsCommandTest {
  @TempDir static Path certs;
  @TempDir Path home;
  static Path serverP12;
  static Path serverPem;

  @BeforeAll
  static void createCertificates() {
    serverP12 = TestTls.keypair(certs, "server", "pacs-tls");
    serverPem = TestTls.exportPem(serverP12, certs.resolve("server.pem"));
  }

  @Test
  void savedTlsNodeVerifiesCertificateFromConfigDirectory() throws Exception {
    try (var scp = TestScp.startTls("PACS", serverP12, null)) {
      var h = CliHarness.withHome(home);
      String address = "PACS@127.0.0.1:" + scp.port();
      var added = h.run("node", "add", "pacs", address, "--tls", "--format", "json");
      assertThat(added.exitCode()).as(added.stdout()).isZero();
      ContractAssertions.assertValid("node", added.stdoutJson());
      assertThat(added.stdoutJson().at("/result/node/tls/enabled").asBoolean()).isTrue();
      assertThat(h.run("node", "list").stdout()).contains("[TLS]");

      var untrusted = h.run("echo", "pacs", "--format", "json");
      assertThat(untrusted.exitCode()).isOne();
      assertThat(untrusted.stdoutJson().at("/error/code").asText()).isEqualTo("TLS_UNTRUSTED_CERTIFICATE");
      assertThat(untrusted.stdoutJson().at("/diagnosis/tls/peerSubject").asText()).contains("CN=pacs-tls");

      Files.createDirectories(home.resolve("config/tls/ca"));
      Files.copy(serverPem, home.resolve("config/tls/ca/hospital.pem"));
      var ok = h.run("echo", "pacs", "--format", "json");
      assertThat(ok.exitCode()).as(ok.stdout()).isZero();
      ContractAssertions.assertValid("echo", ok.stdoutJson());
      assertThat(ok.stdoutJson().at("/diagnosis/tls/protocol").asText()).startsWith("TLSv1.");
      assertThat(ok.stdoutJson().path("warnings").size()).isZero();
      assertThat(h.run("echo", "pacs").stdout()).contains("TLS：TLSv1.", "对方证书：CN=pacs-tls");
    }
  }

  @Test
  void adHocAddressWithInsecureFlagWarns() {
    try (var scp = TestScp.startTls("PACS", serverP12, null)) {
      var h = CliHarness.withHome(home);
      String address = "PACS@127.0.0.1:" + scp.port();
      var plain = h.run("echo", address, "--format", "json");
      assertThat(plain.exitCode()).isOne();
      var r = h.run("echo", address, "--tls-insecure", "--format", "json");
      assertThat(r.exitCode()).as(r.stdout()).isZero();
      assertThat(r.stdoutJson().at("/warnings/0/code").asText()).isEqualTo("TLS_INSECURE");
      assertThat(r.stdoutJson().at("/diagnosis/tls/insecure").asBoolean()).isTrue();
    }
  }
}
