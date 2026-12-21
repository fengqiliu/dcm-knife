package io.dcmknife.cli;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestHl7;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ScpHl7CommandTest {
  @Test
  void receivesOneMessageThenExits(@TempDir Path dir) throws Exception {
    var h = CliHarness.withHome(dir.resolve("home"));
    byte[] message = TestHl7.order("C1", "UNICODE UTF-8", "张三").getBytes(UTF_8);
    Path file = Files.write(dir.resolve("a.hl7"), message);
    var proc = h.runAsync("scp", "hl7", "--port", "0", "--bind", "127.0.0.1", "--max-files", "1", "--format",
        "jsonl");
    int port = proc.awaitEvent("scp_started").path("port").asInt();
    assertThat(h.run("hl7", "send", "127.0.0.1:" + port, file.toString()).exitCode()).isZero();
    var r = proc.await(Duration.ofSeconds(20));
    assertThat(r.exitCode()).as(r.stderr()).isZero();
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("scp", l));
    assertThat(lines).extracting(l -> l.path("event").asText()).contains("hl7_received", "hl7_connection");
    ContractAssertions.assertValid("scp", r.lastJsonLine());
    assertThat(r.lastJsonLine().at("/result/exitReason").asText()).isEqualTo("MAX_FILES");
    assertThat(r.stdout()).doesNotContain("张三", TestHl7.PATIENT_ID);
    try (var files = Files.list(dir.resolve("home/data/hl7"))) {
      assertThat(files).singleElement().satisfies(f -> assertThat(Files.readAllBytes(f)).isEqualTo(message));
    }
  }

  @Test
  void textModeDescribesEachMessage(@TempDir Path dir) throws Exception {
    var h = CliHarness.withHome(dir.resolve("home"));
    Path file = Files.write(dir.resolve("a.hl7"), TestHl7.order("C1", "", "张三").getBytes(UTF_8));
    int port = io.dcmknife.testing.TestScp.freePort();
    var proc = h.runAsync("scp", "hl7", "--port", String.valueOf(port), "--bind", "127.0.0.1", "--ack", "ae",
        "--duration", "4");
    CliHarness.CliRun sent;
    long deadline = System.nanoTime() + 3_000_000_000L;
    do {
      sent = h.run("hl7", "send", "127.0.0.1:" + port, file.toString(), "--format", "json");
    } while (sent.stdout().contains("CONNECTION_REFUSED") && System.nanoTime() < deadline);
    assertThat(sent.stdoutJson().at("/error/code").asText()).isEqualTo("HL7_REJECTED");
    var r = proc.await(Duration.ofSeconds(20));
    assertThat(r.stdout()).contains("已启动", "收到 ORM^O01", "C1", "应答 AE", "收到消息 1 条", "连接 ");
  }

  @Test
  void rejectsBadOptions() {
    assertThat(CliHarness.run("scp", "hl7", "--ack", "xx", "--format", "json").exitCode()).isEqualTo(2);
    assertThat(CliHarness.run("scp", "hl7", "--ack-delay", "301", "--format", "json").exitCode()).isEqualTo(2);
  }

  /** 使用说明让人看“有连接但没有消息”，文本模式必须显示出来。 */
  @Test
  void textModeShowsConnectionsWithoutMessages(@TempDir Path dir) throws Exception {
    var h = CliHarness.withHome(dir.resolve("home"));
    int port = io.dcmknife.testing.TestScp.freePort();
    var proc = h.runAsync("scp", "hl7", "--port", String.valueOf(port), "--bind", "127.0.0.1", "--max-associations",
        "1", "--duration", "15");
    long deadline = System.nanoTime() + 5_000_000_000L;
    while (true) {
      try (var socket = new java.net.Socket("127.0.0.1", port)) {
        break;
      } catch (java.net.ConnectException e) {
        assertThat(System.nanoTime()).isLessThan(deadline);
        Thread.sleep(50);
      }
    }
    assertThat(proc.await(Duration.ofSeconds(20)).stdout()).contains("没有收到消息");
  }
}
