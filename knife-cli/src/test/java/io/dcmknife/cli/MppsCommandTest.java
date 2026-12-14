package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.mwl.MwlScp;
import io.dcmknife.core.mwl.MwlScpOptions;
import io.dcmknife.core.mwl.WorklistSource;
import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MppsCommandTest {
  @TempDir Path dir;
  MwlScp scp;

  String start() {
    Path data = dir.resolve("worklist.json");
    WorklistSource.writeSample(data);
    scp = new MwlScp(new MwlScpOptions("RIS", "127.0.0.1", 0, data, Set.of(), true, dir.resolve("mpps")),
        e -> { }, null);
    scp.start();
    return "RIS@127.0.0.1:" + scp.port();
  }

  @AfterEach
  void stop() {
    if (scp != null) scp.stop();
  }

  @Test
  void reportsCompletedExamWithoutPatientValues() throws Exception {
    String target = start();
    var h = CliHarness.withHome(dir.resolve("home"));
    String study = TestDicom.newUid();
    Path a = TestDicom.ct().patient("张三", "P0001").study(study).set(Tag.AccessionNumber, VR.SH, "ACC0001")
        .write(dir.resolve("exam/a.dcm"));
    byte[] original = Files.readAllBytes(a);
    TestDicom.ct().patient("张三", "P0001").study(study).write(dir.resolve("exam/b.dcm"));

    var r = h.run("mpps", target, dir.resolve("exam").toString(), a.toString(), "--format", "json");
    assertThat(r.exitCode()).as(r.stdout()).isZero();
    ContractAssertions.assertValid("mpps", r.stdoutJson());
    var v = r.stdoutJson().path("result");
    assertThat(v.path("requestedStatus").asText()).isEqualTo("COMPLETED");
    assertThat(v.path("instances").asInt()).isEqualTo(2);
    assertThat(v.path("duplicates").asInt()).isOne();
    assertThat(v.path("series").asInt()).isEqualTo(2);
    assertThat(v.path("accessionNumber").asText()).isEqualTo("ACC0001");
    assertThat(v.at("/create/hex").asText()).isEqualTo("0x0000");
    assertThat(v.at("/set/hex").asText()).isEqualTo("0x0000");
    assertThat(r.stdout()).doesNotContain("张三", "P0001");
    assertThat(dir.resolve("mpps/" + v.path("sopInstanceUid").asText() + ".dcm")).isRegularFile();
    assertThat(Files.readAllBytes(a)).isEqualTo(original);

    var text = h.run("mpps", target, a.toString(), "--status", "in-progress");
    assertThat(text.exitCode()).as(text.stdout()).isZero();
    assertThat(text.stdout()).contains("N-CREATE（IN PROGRESS）：0x0000").doesNotContain("N-SET");
  }

  @Test
  void rejectsMixedExamsAndUnknownStatus() {
    String target = start();
    var h = CliHarness.withHome(dir.resolve("home"));
    TestDicom.ct().write(dir.resolve("mixed/a.dcm"));
    TestDicom.ct().write(dir.resolve("mixed/b.dcm"));
    var mixed = h.run("mpps", target, dir.resolve("mixed").toString(), "--format", "json");
    assertThat(mixed.exitCode()).isEqualTo(2);
    assertThat(mixed.stdoutJson().at("/error/message").asText()).contains("Study Instance UID");

    var bad = h.run("mpps", target, dir.resolve("mixed/a.dcm").toString(), "--status", "done", "--format", "json");
    assertThat(bad.exitCode()).isEqualTo(2);
    assertThat(bad.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }

  @Test
  void productionNodeNeedsConfirmation() {
    String target = start();
    var h = CliHarness.withHome(dir.resolve("home"));
    assertThat(h.run("node", "add", "ris", target, "--production").exitCode()).isZero();
    Path f = TestDicom.ct().write(dir.resolve("p.dcm"));
    var denied = h.run("mpps", "ris", f.toString(), "--format", "json");
    assertThat(denied.exitCode()).isEqualTo(3);
    assertThat(denied.stdoutJson().at("/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
    var ok = h.run("mpps", "ris", f.toString(), "--confirm-production", "ris", "--format", "json");
    assertThat(ok.exitCode()).as(ok.stdout()).isZero();
  }
}
