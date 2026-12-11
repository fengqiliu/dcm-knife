package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestScp;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class EchoCommandTest {
  @Test
  void echoAdHocJson() {
    try (var scp = TestScp.start("ECHOSCP").withEcho()) {
      var r = CliHarness.run("echo", "ECHOSCP@127.0.0.1:" + scp.port(), "--format", "json");
      assertThat(r.exitCode()).isZero();
      assertThat(r.stdoutJson().at("/diagnosis/outcome").asText()).isEqualTo("ESTABLISHED");
      assertThat(r.stdoutJson().at("/result/status/hex").asText()).isEqualTo("0x0000");
      ContractAssertions.assertValid("echo", r.stdoutJson());
    }
  }

  @Test
  void rejectedExit1AndTextShowsHint() {
    try (var scp = TestScp.start("ECHOSCP").withEcho()) {
      var r = CliHarness.run("echo", "WRONG@127.0.0.1:" + scp.port());
      assertThat(r.exitCode()).isEqualTo(1);
      assertThat(r.stdout()).contains("AE Title").contains("建议");
    }
  }

  @Test
  void savedNodeAndCallingAeOption(@TempDir Path d) {
    try (var scp = TestScp.start("ECHOSCP").withEcho().rejectCallingAe("DCMKNIFE")) {
      var h = CliHarness.withHome(d.resolve("home"));
      h.run("node", "add", "pacs", "ECHOSCP@127.0.0.1:" + scp.port());
      var rejected = h.run("echo", "pacs", "--format", "json");
      assertThat(rejected.exitCode()).isEqualTo(1);
      assertThat(rejected.stdoutJson().at("/error/code").asText()).isEqualTo("ASSOC_REJECTED_CALLING_AE");
      ContractAssertions.assertValid("echo", rejected.stdoutJson());
      var ok = h.run("echo", "pacs", "--calling-ae", "OTHER", "--format", "json");
      assertThat(ok.exitCode()).isZero();
      assertThat(ok.stdoutJson().at("/result/node").asText()).isEqualTo("pacs");
    }
  }

  @Test
  void closedPortJsonl() {
    var r = CliHarness.run("echo", "X@127.0.0.1:" + TestScp.freePort(), "--connect-timeout", "2",
        "--format", "jsonl");
    assertThat(r.exitCode()).isEqualTo(1);
    assertThat(r.lastJsonLine().at("/error/code").asText()).isEqualTo("CONNECTION_REFUSED");
    assertThat(r.lastJsonLine().at("/diagnosis/outcome").asText()).isEqualTo("FAILED");
  }

  @Test
  void unknownNodeIsNodeNotFound() {
    var r = CliHarness.run("echo", "nosuch", "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("NODE_NOT_FOUND");
  }
}
