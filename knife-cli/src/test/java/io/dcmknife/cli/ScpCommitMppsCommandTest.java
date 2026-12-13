package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.dcmknife.core.mwl.TestMppsScu;
import io.dcmknife.core.stgcmt.CommitItem;
import io.dcmknife.core.stgcmt.TestCommitScu;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestSender;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ScpCommitMppsCommandTest {
  static final String WARNING = "设备收到成功的存储承诺后可能删除本地影像，测试时请确认设备的自动删除设置。";

  @Test
  void commitOptionsReachTheScp(@TempDir Path d) throws Exception {
    Attributes ds = TestDicom.ct().attributes();
    Path f = TestDicom.writeAttributes(d.resolve("a.dcm"), ds);
    String iuid = ds.getString(Tag.SOPInstanceUID);
    var proc = CliHarness.withTempHome().runAsync("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--max-associations", "2", "--format", "jsonl", "--dir", d.resolve("r").toString(),
        "--commit-reply", "same", "--commit-fail-uid", iuid, "--commit-fail-reason", "0x0111");
    JsonNode started = proc.awaitEvent("scp_started");
    ContractAssertions.assertEventValid("scp", started);
    assertThat(started.path("commit").asBoolean()).isTrue();
    int port = started.path("port").asInt();
    assertThat(TestSender.send(port, "DCMKNIFE", "MODALITY", f)).isZero();
    try (var scu = new TestCommitScu("MODALITY")) {
      assertThat(scu.request(port, "DCMKNIFE", TestDicom.newUid(),
          List.of(new CommitItem(UID.CTImageStorage, iuid)), 5_000)).isZero();
      var report = scu.awaitReport(5_000);
      assertThat(report.eventTypeId()).isEqualTo(2);
      assertThat(report.info().getNestedDataset(Tag.FailedSOPSequence).getInt(Tag.FailureReason, 0))
          .isEqualTo(0x0111);
    }

    var r = proc.await(Duration.ofSeconds(20));
    assertThat(r.exitCode()).isZero();
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("scp", l));
    assertThat(lines).anySatisfy(l -> {
      assertThat(l.path("event").asText()).isEqualTo("commit_report");
      assertThat(l.path("ok").asBoolean()).isTrue();
      assertThat(l.path("mode").asText()).isEqualTo("same");
      assertThat(l.at("/failures/0/reason").asText()).isEqualTo("0x0111");
    });
    assertThat(lines).anySatisfy(l -> assertThat(l.path("event").asText()).isEqualTo("commit_request"));
    ContractAssertions.assertValid("scp", r.lastJsonLine());
    assertThat(r.lastJsonLine().at("/result/commitRequests").asInt()).isEqualTo(1);
    assertThat(r.lastJsonLine().at("/result/commitReportsFailed").asInt()).isZero();
  }

  @Test
  void noCommitOmitsCommitFlag(@TempDir Path d) {
    var r = CliHarness.withTempHome().run("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--duration", "1",
        "--no-commit", "--format", "jsonl", "--dir", d.toString());
    assertThat(r.exitCode()).isZero();
    JsonNode started = r.stdoutJsonLines().getFirst();
    assertThat(started.path("event").asText()).isEqualTo("scp_started");
    assertThat(started.has("commit")).isFalse();
    assertThat(r.lastJsonLine().at("/result").has("commitRequests")).isFalse();
    assertThat(r.stderr()).doesNotContain(WARNING);
  }

  @Test
  void commitWarningGoesToStderrNotStdout(@TempDir Path d) {
    var r = CliHarness.withTempHome().run("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--duration", "1",
        "--format", "jsonl", "--dir", d.toString());
    assertThat(r.exitCode()).isZero();
    assertThat(r.stderr()).contains(WARNING);
    assertThat(r.stdout()).doesNotContain("自动删除");
    var text = CliHarness.withTempHome().run("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--duration",
        "1", "--dir", d.toString());
    assertThat(text.stderr()).contains(WARNING);
    assertThat(text.stdout()).doesNotContain("自动删除");
  }

  /** 存储承诺与 --max-files/--max-associations 同用时提醒：到数即停止监听，收不到之后的承诺请求。 */
  @Test
  void commitWithCountLimitWarns(@TempDir Path d) {
    for (String limit : new String[] {"--max-files", "--max-associations"}) {
      var r = CliHarness.withTempHome().run("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--duration",
          "1", limit, "5", "--format", "jsonl", "--dir", d.toString());
      assertThat(r.exitCode()).isZero();
      var lines = r.stdoutJsonLines();
      lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("scp", l));
      assertThat(lines).as(limit).anySatisfy(l -> {
        assertThat(l.path("event").asText()).isEqualTo("warning");
        assertThat(l.path("code").asText()).isEqualTo("COMMIT_STOPS_AT_LIMIT");
        assertThat(l.path("message").asText()).contains(limit, "N-ACTION");
        assertThat(l.path("hint").asText()).contains("--idle-timeout", "--duration");
      });
      ContractAssertions.assertValid("scp", r.lastJsonLine());
      assertThat(r.lastJsonLine().path("warnings").findValuesAsText("code")).contains("COMMIT_STOPS_AT_LIMIT");
    }
    var text = CliHarness.withTempHome().run("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--duration",
        "1", "--max-files", "5", "--dir", d.toString());
    assertThat(text.stderr()).contains("警告：", "--max-files");
    var noCommit = CliHarness.withTempHome().run("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--duration", "1", "--max-files", "5", "--no-commit", "--format", "jsonl", "--dir", d.toString());
    assertThat(noCommit.stdout()).doesNotContain("COMMIT_STOPS_AT_LIMIT");
    var idle = CliHarness.withTempHome().run("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--duration", "1", "--format", "jsonl", "--dir", d.toString());
    assertThat(idle.stdout()).doesNotContain("COMMIT_STOPS_AT_LIMIT");
  }

  /** --commit-reply-to 的节点名在启动时检查，不等到回报时才失败。 */
  @Test
  void commitReplyToUnknownNodeFailsAtStartup(@TempDir Path d) {
    var h = CliHarness.withTempHome();
    var r = h.run("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--duration", "1",
        "--commit-reply-to", "nosuch", "--format", "json", "--dir", d.toString());
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("NODE_NOT_FOUND");
    assertThat(r.stdoutJson().at("/error/message").asText()).contains("nosuch");
    ContractAssertions.assertEnvelopeValid(r.stdoutJson());

    assertThat(h.run("node", "add", "ct1", "CT01@127.0.0.1:104").exitCode()).isZero();
    var ok = h.run("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--duration", "1",
        "--commit-reply-to", "ct1", "--format", "json", "--dir", d.toString());
    assertThat(ok.exitCode()).isZero();
    var adHoc = h.run("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--duration", "1",
        "--commit-reply-to", "CT01@127.0.0.1:104", "--format", "json", "--dir", d.toString());
    assertThat(adHoc.exitCode()).isZero();
    var badPort = h.run("scp", "store", "--commit-reply-to", "CT01@127.0.0.1:99999", "--format", "json");
    assertThat(badPort.exitCode()).isEqualTo(2);
    assertThat(badPort.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }

  /** --commit-delay 最多 300 秒：停止时要等 delay 加 15 秒，过大会让 Ctrl+C 和界面停止等太久。 */
  @Test
  void commitDelayIsCappedAt300Seconds(@TempDir Path d) {
    var r = CliHarness.withTempHome().run("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--duration", "1",
        "--commit-delay", "301", "--format", "json", "--dir", d.toString());
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
    assertThat(r.stdoutJson().at("/error/message").asText()).contains("300");
    var ok = CliHarness.withTempHome().run("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--duration", "1",
        "--commit-delay", "300", "--format", "json", "--dir", d.toString());
    assertThat(ok.exitCode()).isZero();
  }

  @Test
  void invalidCommitOptionsAreInvalidArgument() {
    for (String[] bad : new String[][] {
        {"--commit-reply", "bogus"},
        {"--commit-reply-to", "AE@host"},
        {"--commit-fail-every", "0"},
        {"--commit-fail-reason", "xyz"},
        {"--commit-delay", "-1"},
        {"--commit-reply-port", "70000"}}) {
      String[] args = new String[bad.length + 4];
      args[0] = "scp";
      args[1] = "store";
      System.arraycopy(bad, 0, args, 2, bad.length);
      args[bad.length + 2] = "--format";
      args[bad.length + 3] = "json";
      var r = CliHarness.withTempHome().run(args);
      assertThat(r.exitCode()).as(String.join(" ", bad)).isEqualTo(2);
      assertThat(r.stdoutJson().at("/error/code").asText()).as(String.join(" ", bad))
          .isEqualTo("INVALID_ARGUMENT");
    }
  }

  @Test
  void mppsDirDefaultsUnderDataAndEventsMatchSchema(@TempDir Path d) throws Exception {
    var h = CliHarness.withHome(d.resolve("home"));
    h.run("scp", "mwl", "--init-sample");
    var proc = h.runAsync("scp", "mwl", "--port", "0", "--bind", "127.0.0.1", "--max-associations", "1",
        "--format", "jsonl");
    JsonNode started = proc.awaitEvent("scp_started");
    assertThat(started.path("mpps").asBoolean()).isTrue();
    assertThat(Path.of(started.path("mppsDir").asText())).isEqualTo(d.resolve("home/data/mpps"));
    String iuid = TestDicom.newUid();
    try (var scu = new TestMppsScu(started.path("port").asInt(), "DCMKNIFE")) {
      assertThat(scu.create(iuid, mpps()).status()).isZero();
    }

    var r = proc.await(Duration.ofSeconds(20));
    assertThat(r.exitCode()).isZero();
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("scp", l));
    assertThat(lines).anySatisfy(l -> {
      assertThat(l.path("event").asText()).isEqualTo("mpps_received");
      assertThat(l.at("/worklistMatch/matched").asBoolean()).isTrue();
    });
    ContractAssertions.assertValid("scp", r.lastJsonLine());
    assertThat(r.lastJsonLine().at("/result/mppsCreated").asInt()).isEqualTo(1);
    assertThat(d.resolve("home/data/mpps/" + iuid + ".dcm")).isRegularFile();
  }

  @Test
  void noMppsOmitsMppsFlag(@TempDir Path d) {
    var h = CliHarness.withHome(d.resolve("home"));
    h.run("scp", "mwl", "--init-sample");
    var r = h.run("scp", "mwl", "--port", "0", "--bind", "127.0.0.1", "--duration", "1", "--no-mpps",
        "--format", "jsonl");
    assertThat(r.exitCode()).isZero();
    assertThat(r.stdoutJsonLines().getFirst().has("mpps")).isFalse();
    assertThat(r.lastJsonLine().at("/result").has("mppsCreated")).isFalse();
  }

  static Attributes mpps() {
    Attributes a = new Attributes();
    a.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    a.setString(Tag.PatientName, VR.PN, "张三");
    a.setString(Tag.PatientID, VR.LO, "P0001");
    a.setString(Tag.PerformedProcedureStepID, VR.SH, "PPS1");
    a.setString(Tag.PerformedStationAETitle, VR.AE, "CT01");
    a.setString(Tag.PerformedProcedureStepStartDate, VR.DA, "20261213");
    a.setString(Tag.PerformedProcedureStepStartTime, VR.TM, "090000");
    a.setString(Tag.PerformedProcedureStepStatus, VR.CS, "IN PROGRESS");
    a.setString(Tag.Modality, VR.CS, "CT");
    Sequence sps = a.newSequence(Tag.ScheduledStepAttributesSequence, 1);
    Attributes item = new Attributes();
    item.setString(Tag.AccessionNumber, VR.SH, "ACC0001");
    item.setString(Tag.StudyInstanceUID, VR.UI, TestDicom.newUid());
    sps.add(item);
    return a;
  }
}
