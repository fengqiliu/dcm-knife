package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.core.stgcmt.CommitOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CommitCommandTest {
  @TempDir Path dir;
  StorageScp scp;

  String start(CommitOptions options) {
    var opts = new StorageScpOptions("PACS", "127.0.0.1", TestScp.freePort(), dir.resolve("recv"),
        null, null, null, null, options);
    scp = new StorageScp(opts, e -> {}, null);
    scp.start();
    return "PACS@127.0.0.1:" + scp.port();
  }

  @AfterEach
  void stop() {
    if (scp != null) scp.stop();
  }

  @Test
  void commitsStoredImageOnceAndReportsMissingInstance() throws Exception {
    String target = start(CommitOptions.DEFAULT);
    var h = CliHarness.withHome(dir.resolve("home"));
    Path first = TestDicom.ct().write(dir.resolve("src/first.dcm"));
    byte[] original = Files.readAllBytes(first);
    assertThat(h.run("store", target, first.toString()).exitCode()).isZero();
    var ok = h.run("commit", target, first.toString(), first.toString(), "--format", "json");
    assertThat(ok.exitCode()).as(ok.stdout()).isZero();
    ContractAssertions.assertValid("commit", ok.stdoutJson());
    var v = ok.stdoutJson().path("result");
    assertThat(v.path("requested").asInt()).isOne();
    assertThat(v.path("duplicates").asInt()).isOne();
    assertThat(v.path("actionStatus").asText()).isEqualTo("0x0000");
    assertThat(v.at("/report/succeeded").asInt()).isOne();
    assertThat(v.path("transactionUid").asText()).matches("[0-9.]+");
    assertThat(ok.stdoutJson().at("/diagnosis/outcome").asText()).isEqualTo("ESTABLISHED");
    assertThat(h.run("commit", target, first.toString()).stdout()).contains("存储承诺", "成功 1");
    TestDicom.ct().write(dir.resolve("src/missing.dcm"));
    var mixed = h.run("commit", target, dir.resolve("src").toString(), "--format", "jsonl");
    assertThat(mixed.exitCode()).as(mixed.stdout()).isOne();
    var json = mixed.lastJsonLine();
    ContractAssertions.assertValid("commit", json);
    assertThat(json.at("/result/transactionUid")).isNotEqualTo(v.path("transactionUid"));
    assertThat(json.at("/result/report/succeeded").asInt()).isOne();
    assertThat(json.at("/result/report/failed").asInt()).isOne();
    assertThat(json.at("/result/report/failures/0/reason").asInt()).isEqualTo(0x0112);
    assertThat(Files.readAllBytes(first)).isEqualTo(original);
  }

  @Test
  void unsupportedCommitmentPreservesNegotiationDiagnosis() throws Exception {
    String target = start(new CommitOptions(false, null, null, null, null, null));
    Path f = TestDicom.ct().write(dir.resolve("image.dcm"));
    var r = CliHarness.withHome(dir.resolve("home")).run("commit", target, f.toString(), "--format", "json");
    assertThat(r.exitCode()).isOne();
    ContractAssertions.assertValid("commit", r.stdoutJson());
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("NO_ACCEPTED_PRESENTATION_CONTEXT");
    assertThat(r.stdoutJson().at("/diagnosis/presentationContexts").size()).isOne();
    assertThat(r.stdoutJson().at("/result/actionStatus").isMissingNode()).isTrue();
    assertThat(r.stdoutJson().at("/result/report").isMissingNode()).isTrue();
  }

  @Test
  void acceptedActionAloneIsNotACommitment() throws Exception {
    String target = start(new CommitOptions(true, CommitOptions.ReplyMode.SAME, null, null, null,
        Duration.ofSeconds(2)));
    Path f = TestDicom.ct().write(dir.resolve("a.dcm"));
    var r = CliHarness.withHome(dir.resolve("home")).run("commit", target, f.toString(),
        "--report-timeout", "1", "--format", "json");
    assertThat(r.exitCode()).isOne();
    ContractAssertions.assertValid("commit", r.stdoutJson());
    assertThat(r.stdoutJson().at("/result/actionStatus").asText()).isEqualTo("0x0000");
    assertThat(r.stdoutJson().at("/result/report").isMissingNode()).isTrue();
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("COMMIT_REPORT_TIMEOUT");
  }

  @Test
  void rejectsConflictingSopClassesAndEmptyDirectoriesBeforeConnecting() throws Exception {
    var h = CliHarness.withHome(dir.resolve("home"));
    String target = "PACS@127.0.0.1:" + TestScp.freePort();
    Path src = Files.createDirectory(dir.resolve("src"));
    assertThat(h.run("commit", target, src.toString()).exitCode()).isEqualTo(2);
    TestDicom.ct().sop("2.25.42").write(src.resolve("first.dcm"));
    TestDicom.mr().sop("2.25.42").write(src.resolve("second.dcm"));
    var r = h.run("commit", target, src.toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/message").asText()).contains("不同 SOP 类");
    assertThat(r.stdoutJson().has("diagnosis")).isFalse();
  }

  @Test
  void validationPrecedesNetworkAndProductionAliasesNeedConfirmation() throws Exception {
    var h = CliHarness.withHome(dir.resolve("home"));
    String target = "PACS@127.0.0.1:" + TestScp.freePort();
    Path f = TestDicom.ct().write(dir.resolve("a.dcm"));
    assertThat(h.run("commit", target, f.toString(), "--report-timeout", "0").exitCode()).isEqualTo(2);
    Path bad = Files.writeString(dir.resolve("bad.txt"), "bad");
    var invalid = h.run("commit", target, f.toString(), bad.toString(), "--format", "json");
    assertThat(invalid.stdoutJson().at("/error/code").asText()).isEqualTo("NOT_DICOM");
    assertThat(h.run("node", "add", "prod", target, "--production").exitCode()).isZero();
    assertThat(h.run("commit", target, f.toString()).exitCode()).isEqualTo(3);
    assertThat(h.run("commit", "prod", f.toString(), "--confirm-production", "wrong").exitCode()).isEqualTo(3);
    var confirmed = h.run("commit", target, f.toString(), "--confirm-production", "prod", "--format", "json");
    assertThat(confirmed.stdoutJson().at("/error/code").asText()).isEqualTo("CONNECTION_REFUSED");
    ContractAssertions.assertValid("commit", confirmed.stdoutJson());
  }

  @Test
  void receivesReportOnNewAssociationFromOptionOrSettings() throws Exception {
    int listen = TestScp.freePort();
    String target = start(new CommitOptions(true, CommitOptions.ReplyMode.NEW, null, listen, null, null));
    var h = CliHarness.withHome(dir.resolve("home"));
    Path f = TestDicom.ct().write(dir.resolve("a.dcm"));
    assertThat(h.run("store", target, f.toString()).exitCode()).isZero();

    var noListener = h.run("commit", target, f.toString(), "--report-timeout", "2", "--format", "json");
    assertThat(noListener.exitCode()).isOne();
    assertThat(noListener.stdoutJson().at("/result/listenPort").isMissingNode()).isTrue();

    var r = h.run("commit", target, f.toString(), "--listen-port", String.valueOf(listen), "--format", "json");
    assertThat(r.exitCode()).as(r.stdout()).isZero();
    ContractAssertions.assertValid("commit", r.stdoutJson());
    assertThat(r.stdoutJson().at("/result/listenPort").asInt()).isEqualTo(listen);
    assertThat(r.stdoutJson().at("/result/reportVia").asText()).isEqualTo("new");
    assertThat(r.stdoutJson().at("/result/reportFrom").asText()).startsWith("PACS@");

    Files.writeString(dir.resolve("home/config/settings.json"), "{\"commitListenPort\":" + listen + "}");
    var text = h.run("commit", target, f.toString());
    assertThat(text.exitCode()).as(text.stdout()).isZero();
    assertThat(text.stdout()).contains("同时在端口 " + listen, "经另开关联回报");
    assertThat(h.run("commit", target, f.toString(), "--listen-port", "70000").exitCode()).isEqualTo(2);
  }
}
