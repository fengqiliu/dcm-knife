package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestSender;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ScpStoreCommandTest {
  @Test
  void jsonlEventsAndExitOnMaxFiles(@TempDir Path d) throws Exception {
    Path recv = d.resolve("收图 目录");
    Path f = TestDicom.ct().patient("A", "P1").write(d.resolve("a.dcm"));
    var proc = CliHarness.withTempHome().runAsync("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--max-files", "1", "--format", "jsonl", "--dir", recv.toString());
    var started = proc.awaitEvent("scp_started");
    ContractAssertions.assertEventValid("scp", started);
    int port = started.path("port").asInt();
    assertThat(port).isPositive();
    assertThat(TestSender.send(port, "DCMKNIFE", "MODALITY", f)).isZero();
    var r = proc.await(Duration.ofSeconds(20));
    assertThat(r.exitCode()).isZero();
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("scp", l));
    assertThat(lines).extracting(l -> l.path("event").asText()).contains("file_stored");
    var last = r.lastJsonLine();
    assertThat(last.at("/result/exitReason").asText()).isEqualTo("MAX_FILES");
    assertThat(last.at("/result/filesStored").asInt()).isEqualTo(1);
    ContractAssertions.assertValid("scp", last);
    try (var files = Files.walk(recv)) {
      assertThat(files.filter(p -> p.toString().endsWith(".dcm"))).hasSize(1);
    }
  }

  @Test
  void textPrintsOneLinePerFileAndStopsOnDuration(@TempDir Path d) throws Exception {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    var proc = CliHarness.withTempHome().runAsync("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--duration", "3", "--format", "jsonl", "--dir", d.resolve("r").toString());
    int port = proc.awaitEvent("scp_started").path("port").asInt();
    TestSender.send(port, "DCMKNIFE", "CT01", f);
    var r = proc.await(Duration.ofSeconds(20));
    assertThat(r.lastJsonLine().at("/result/exitReason").asText()).isEqualTo("DURATION");

    var text = CliHarness.withTempHome().runAsync("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--idle-timeout", "2", "--dir", d.resolve("r2").toString(), "--verbose");
    var tr = text.await(Duration.ofSeconds(20));
    assertThat(tr.exitCode()).isZero();
    assertThat(tr.stdout()).contains("已停止", "IDLE_TIMEOUT");
  }

  @Test
  void portInUseExit2(@TempDir Path d) throws Exception {
    try (var socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
      var r = CliHarness.run("scp", "store", "--port", String.valueOf(socket.getLocalPort()), "--bind",
          "127.0.0.1", "--dir", d.toString(), "--format", "json");
      assertThat(r.exitCode()).isEqualTo(2);
      assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("PORT_IN_USE");
    }
  }

  @Test
  void respondStatusOptionAndParsing(@TempDir Path d) throws Exception {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    var proc = CliHarness.withTempHome().runAsync("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--respond-status", "0xA700", "--max-associations", "1", "--format", "jsonl",
        "--dir", d.resolve("r").toString());
    int port = proc.awaitEvent("scp_started").path("port").asInt();
    assertThat(TestSender.send(port, "DCMKNIFE", "CT01", f)).isEqualTo(0xA700);
    var r = proc.await(Duration.ofSeconds(20));
    assertThat(r.lastJsonLine().at("/result/failures").asInt()).isEqualTo(1);
    assertThat(r.lastJsonLine().at("/result/exitReason").asText()).isEqualTo("MAX_ASSOCIATIONS");
    var bad = CliHarness.run("scp", "store", "--respond-status", "xyz", "--format", "json");
    assertThat(bad.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }
}
