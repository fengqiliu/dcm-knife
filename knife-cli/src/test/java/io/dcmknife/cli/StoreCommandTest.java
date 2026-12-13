package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class StoreCommandTest {
  private static StorageScp receiver(Path dir, Integer status) {
    var scp = new StorageScp(new StorageScpOptions("RECV", "127.0.0.1", 0, dir, Set.of(), Set.of(), Set.of(),
        status), e -> { }, null);
    scp.start();
    return scp;
  }

  @Test
  void jsonlLastLineIsResultAndContract(@TempDir Path d) throws Exception {
    Path in = d.resolve("影像 数据");
    TestDicom.ct().write(in.resolve("a.dcm"));
    TestDicom.ct().write(in.resolve("b.dcm"));
    Files.writeString(in.resolve("readme.txt"), "hi");
    var scp = receiver(d.resolve("recv"), null);
    try {
      var r = CliHarness.run("store", "RECV@127.0.0.1:" + scp.port(), in.toString(), "--format", "jsonl");
      assertThat(r.exitCode()).isZero();
      var lines = r.stdoutJsonLines();
      lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("store", l));
      var last = r.lastJsonLine();
      ContractAssertions.assertValid("store", last);
      assertThat(last.at("/result/succeeded").asInt()).isEqualTo(2);
      assertThat(last.at("/result/skipped").asInt()).isEqualTo(1);
      assertThat(lines).extracting(l -> l.path("event").asText()).contains("file_result", "association", "progress");
    } finally {
      scp.stop();
    }
  }

  @Test
  void partialFailureExit1(@TempDir Path d) {
    TestDicom.ct().write(d.resolve("in/a.dcm"));
    var scp = receiver(d.resolve("recv"), 0xA700);
    try {
      var r = CliHarness.run("store", "RECV@127.0.0.1:" + scp.port(), d.resolve("in").toString(),
          "--format", "json");
      assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("PARTIAL_FAILURE");
      assertThat(r.exitCode()).isEqualTo(1);
      ContractAssertions.assertValid("store", r.stdoutJson());
      assertThat(r.stdoutJson().at("/result/failures/0/status").asText()).isEqualTo("0xA700");
    } finally {
      scp.stop();
    }
  }

  @Test
  void resumeUnknownJob() {
    var r = CliHarness.run("store", "RECV@127.0.0.1:104", "--resume", "20260101-000000-abcd", "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("JOB_NOT_FOUND");
  }

  @Test
  void productionNeedsConfirmationExit3AndTextSummary(@TempDir Path d) {
    TestDicom.ct().write(d.resolve("in/a.dcm"));
    var scp = receiver(d.resolve("recv"), null);
    try {
      var h = CliHarness.withHome(d.resolve("home"));
      h.run("node", "add", "prod", "RECV@127.0.0.1:" + scp.port(), "--production");
      var denied = h.run("store", "RECV@127.0.0.1:" + scp.port(), d.resolve("in").toString(), "--format", "json");
      assertThat(denied.exitCode()).isEqualTo(3);
      assertThat(denied.stdoutJson().at("/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
      var ok = h.run("store", "prod", d.resolve("in").toString(), "--confirm-production", "prod");
      assertThat(ok.exitCode()).isZero();
      assertThat(ok.stdout()).contains("成功 1", "任务");
    } finally {
      scp.stop();
    }
  }

  @Test
  void aliasAtProductionAddressNeedsProductionConfirmation(@TempDir Path d) {
    TestDicom.ct().write(d.resolve("in/a.dcm"));
    var scp = receiver(d.resolve("recv"), null);
    try {
      var h = CliHarness.withHome(d.resolve("home"));
      h.run("node", "add", "prod", "RECV@127.0.0.1:" + scp.port(), "--production");
      h.run("node", "add", "alias", "RECV@127.0.0.1:" + scp.port());
      var denied = h.run("store", "alias", d.resolve("in").toString(), "--format", "json");
      assertThat(denied.exitCode()).isEqualTo(3);
      assertThat(denied.stdoutJson().at("/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
      assertThat(denied.stdoutJson().at("/error/message").asText()).endsWith("--confirm-production prod");
      var wrong = h.run("store", "alias", d.resolve("in").toString(), "--confirm-production", "alias",
          "--format", "json");
      assertThat(wrong.stdoutJson().at("/error/code").asText()).isEqualTo("PRODUCTION_CONFIRMATION_MISMATCH");
      var ok = h.run("store", "alias", d.resolve("in").toString(), "--confirm-production", "prod",
          "--format", "json");
      assertThat(ok.exitCode()).isZero();
    } finally {
      scp.stop();
    }
  }

  @Test
  void requiresInputsUnlessResume() {
    var r = CliHarness.run("store", "RECV@127.0.0.1:104", "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }
}
