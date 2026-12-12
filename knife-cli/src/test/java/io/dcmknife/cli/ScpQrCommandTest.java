package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.qr.QrIndex;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestSender;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ScpQrCommandTest {
  private static Path images(Path d, int n) {
    for (int i = 0; i < n; i++) {
      TestDicom.ct().patient("ZHANG^SAN", "P1").write(d.resolve("images/" + i + ".dcm"));
    }
    return d.resolve("images");
  }

  @Test
  void reindexOnlyJson(@TempDir Path d) {
    var r = CliHarness.withHome(d.resolve("home")).run("scp", "qr", "--reindex-only", "--dir",
        images(d, 3).toString(), "--format", "json");

    assertThat(r.exitCode()).isZero();
    assertThat(r.stdoutJson().at("/result/indexed").asInt()).isEqualTo(3);
    assertThat(r.stdoutJson().at("/result/done").asBoolean()).isTrue();
    ContractAssertions.assertValid("scp", r.stdoutJson());
  }

  @Test
  void reindexOnlyTextPrintsCounts(@TempDir Path d) {
    var r = CliHarness.withHome(d.resolve("home")).run("scp", "qr", "--reindex-only", "--dir",
        images(d, 2).toString());

    assertThat(r.exitCode()).isZero();
    assertThat(r.stdout()).contains("索引完成", "新增 2");
  }

  @Test
  void serveJsonlEmitsIndexProgressThenStarted(@TempDir Path d) throws Exception {
    var proc = CliHarness.withHome(d.resolve("home")).runAsync("scp", "qr", "--port", "0", "--bind", "127.0.0.1",
        "--duration", "2", "--dir", images(d, 2).toString(), "--format", "jsonl");
    var started = proc.awaitEvent("scp_started");
    assertThat(started.path("indexed").asInt()).isEqualTo(2);

    var r = proc.await(Duration.ofSeconds(20));
    assertThat(r.exitCode()).isZero();
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("scp", l));
    assertThat(lines).extracting(l -> l.path("event").asText())
        .containsSubsequence("index_progress", "scp_started", "result");
    assertThat(r.lastJsonLine().at("/result/exitReason").asText()).isEqualTo("DURATION");
    ContractAssertions.assertValid("scp", r.lastJsonLine());
  }

  @Test
  void missingDirIsFileNotFound(@TempDir Path d) {
    var r = CliHarness.withHome(d.resolve("home")).run("scp", "qr", "--reindex-only", "--dir",
        d.resolve("nope").toString(), "--format", "json");

    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("FILE_NOT_FOUND");
    assertThat(r.stdoutJson().at("/error/hint").asText()).isNotBlank();
  }

  @Test
  void storeUpdatesIndexUnlessDisabled(@TempDir Path d) throws Exception {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    for (boolean disabled : new boolean[] {false, true}) {
      Path home = d.resolve(disabled ? "off" : "on");
      Path recv = home.resolve("recv");
      var args = new java.util.ArrayList<>(java.util.List.of("scp", "store", "--port", "0", "--bind", "127.0.0.1",
          "--max-files", "1", "--dir", recv.toString(), "--format", "jsonl"));
      if (disabled) {
        args.add("--no-index");
      }
      var proc = CliHarness.withHome(home).runAsync(args.toArray(String[]::new));
      int port = proc.awaitEvent("scp_started").path("port").asInt();
      assertThat(TestSender.send(port, "DCMKNIFE", "CT01", f)).isZero();
      assertThat(proc.await(Duration.ofSeconds(20)).exitCode()).isZero();
      try (var index = QrIndex.open(AppPaths.resolve(home, null).indexDb())) {
        assertThat(index.count(recv)).as("disabled=" + disabled).isEqualTo(disabled ? 0 : 1);
      }
    }
  }
}
