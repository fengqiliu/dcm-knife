package io.dcmknife.cli;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestHl7;
import io.dcmknife.testing.TestMllpPeer;
import io.dcmknife.testing.TestScp;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class Hl7CommandTest {
  @TempDir Path dir;
  private CliHarness.Session h;
  private Path good;
  private Path bad;

  @BeforeEach
  void setUp() throws Exception {
    h = CliHarness.withHome(dir.resolve("home"));
    good = Files.write(dir.resolve("good.hl7"), TestHl7.order("C1", "UNICODE UTF-8", "张三").getBytes(UTF_8));
    bad = Files.writeString(dir.resolve("bad.txt"), "hello");
  }

  @Test
  void dumpKeepsGoingAfterABadFile() {
    var r = h.run("hl7", "dump", good.toString(), bad.toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(1);
    var j = r.stdoutJson();
    ContractAssertions.assertValid("hl7", j);
    assertThat(j.at("/error/code").asText()).isEqualTo("PARTIAL_FAILURE");
    assertThat(j.at("/result/total").asInt()).isEqualTo(2);
    assertThat(j.at("/result/failed").asInt()).isEqualTo(1);
    assertThat(j.at("/result/files/0/messages/0/controlId").asText()).isEqualTo("C1");
    assertThat(j.at("/result/files/1/code").asText()).isEqualTo("NOT_HL7");
  }

  @Test
  void singleBadFileReportsItsOwnError() {
    var r = h.run("hl7", "dump", bad.toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(1);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("NOT_HL7");
    ContractAssertions.assertValid("hl7", r.stdoutJson());
    assertThat(h.run("hl7", "dump", dir.resolve("missing").toString(), "--format", "json").exitCode()).isEqualTo(2);
  }

  @Test
  void dumpTextListsFieldsWithChineseNames() throws Exception {
    Path gb = Files.write(dir.resolve("gb.hl7"),
        (TestHl7.order("C1", "UNICODE UTF-8", "张三") + "OBX|1|TX|||a\nb\r").getBytes(TestHl7.GB18030));
    var r = h.run("hl7", "dump", gb.toString());
    assertThat(r.exitCode()).isZero();
    assertThat(r.stdout()).contains("PID-5", "患者姓名", "张三", "声明的 UNICODE UTF-8 与内容不符", "GB18030", "a\\nb");
  }

  @Test
  void dumpTextNeverPassesControlCharactersToTheTerminal() throws Exception {
    Path file = Files.writeString(dir.resolve("esc.hl7"), TestHl7.order("C\u001B[31m1", "", "A\u0007"));
    var r = h.run("hl7", "dump", file.toString());
    assertThat(r.stdout()).contains("C?[31m1", "A?").doesNotContain("\u001B", "\u0007");
  }

  @Test
  void sendReportsAcceptedAndRejected() {
    try (var peer = TestMllpPeer.acking("AA", "AE")) {
      String target = "127.0.0.1:" + peer.port();
      var ok = h.run("hl7", "send", target, good.toString(), "--format", "json");
      assertThat(ok.exitCode()).as(ok.stdout()).isZero();
      ContractAssertions.assertValid("hl7", ok.stdoutJson());
      assertThat(ok.stdoutJson().at("/result/accepted").asInt()).isEqualTo(1);
      assertThat(ok.stdoutJson().path("warnings")).isEmpty();

      var refused = h.run("hl7", "send", target, good.toString(), "--format", "json");
      assertThat(refused.exitCode()).isEqualTo(1);
      ContractAssertions.assertValid("hl7", refused.stdoutJson());
      assertThat(refused.stdoutJson().at("/error/code").asText()).isEqualTo("HL7_REJECTED");
      assertThat(refused.stdoutJson().at("/result/items/0/ack/code").asText()).isEqualTo("AE");

      var text = h.run("hl7", "send", target, good.toString());
      assertThat(text.stdout()).contains("C1", "AE", "对方处理出错");
    }
  }

  @Test
  void unknownOutcomeWarnsAgainstResending() {
    try (var peer = TestMllpPeer.start((n, message, socket) -> { })) {
      var r = h.run("hl7", "send", "127.0.0.1:" + peer.port(), good.toString(), "--response-timeout", "1");
      assertThat(r.exitCode()).isEqualTo(1);
      assertThat(r.stdout() + r.stderr()).contains("结果未知", "不要直接重发");
    }
  }

  @Test
  void sendsNothingWhenAnyFileIsBad() {
    try (var peer = TestMllpPeer.acking("AA")) {
      var r = h.run("hl7", "send", "127.0.0.1:" + peer.port(), good.toString(), bad.toString(), "--format", "json");
      assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("NOT_HL7");
      assertThat(peer.connections()).isZero();
    }
  }

  @Test
  void sendWarnsAboutCharsetButStillSends() throws Exception {
    Path gb = Files.write(dir.resolve("gb.hl7"),
        TestHl7.order("C1", "UNICODE UTF-8", "张三").getBytes(TestHl7.GB18030));
    try (var peer = TestMllpPeer.acking("AA")) {
      var r = h.run("hl7", "send", "127.0.0.1:" + peer.port(), gb.toString(), "--format", "json");
      assertThat(r.exitCode()).isZero();
      assertThat(r.stdoutJson().at("/warnings/0/code").asText()).isEqualTo("HL7_CHARSET");
      assertThat(r.stdoutJson().path("warnings").toString()).doesNotContain("张三");
      assertThat(peer.received().getFirst()).isEqualTo(Files.readAllBytes(gb));
    }
  }

  @Test
  void sendToProductionHostNeedsConfirmation() {
    try (var peer = TestMllpPeer.acking("AA")) {
      assertThat(h.run("node", "add", "pacs", "PACS@127.0.0.1:104", "--production").exitCode()).isZero();
      String target = "127.0.0.1:" + peer.port();
      var r = h.run("hl7", "send", target, good.toString(), "--format", "json");
      assertThat(r.exitCode()).isEqualTo(3);
      assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
      assertThat(peer.connections()).isZero();
      assertThat(h.run("hl7", "send", target, good.toString(), "--confirm-production", "pacs").exitCode()).isZero();
    }
  }

  @Test
  void rejectsBadArguments() {
    String target = "127.0.0.1:" + TestScp.freePort();
    assertThat(h.run("hl7", "send", target, good.toString(), "--response-timeout", "0").exitCode()).isEqualTo(2);
    assertThat(h.run("hl7", "--format", "json").stdoutJson().at("/error/code").asText())
        .isEqualTo("INVALID_ARGUMENT");
  }
}
