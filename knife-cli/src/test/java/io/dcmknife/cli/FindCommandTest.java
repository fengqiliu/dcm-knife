package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.mwl.MwlScp;
import io.dcmknife.core.mwl.MwlScpOptions;
import io.dcmknife.core.mwl.WorklistSource;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class FindCommandTest {
  @TempDir Path t;
  private MwlScp scp;

  @BeforeEach
  void start() {
    Path data = t.resolve("worklist.json");
    WorklistSource.writeSample(data);
    scp = new MwlScp(new MwlScpOptions("MWLSCP", "127.0.0.1", 0, data, Set.of()), e -> { }, null);
    scp.start();
  }

  @AfterEach
  void stop() {
    scp.stop();
  }

  private String node() {
    return "MWLSCP@127.0.0.1:" + scp.port();
  }

  @Test
  void jsonContract() {
    var r = CliHarness.run("find", node(), "--level", "MWL", "-k", "Modality=CT", "--format", "json");
    assertThat(r.exitCode()).isZero();
    var j = r.stdoutJson();
    ContractAssertions.assertValid("find", j);
    assertThat(j.at("/result/count").asInt()).isEqualTo(2);
    assertThat(j.at("/result/matches/0/ScheduledProcedureStepSequence/0/Modality").asText()).isEqualTo("CT");
    assertThat(j.at("/diagnosis/outcome").asText()).isEqualTo("ESTABLISHED");
  }

  @Test
  void textTableShowsChinese() {
    var r = CliHarness.run("find", node(), "--level", "mwl", "-r", "PatientSex");
    assertThat(r.exitCode()).isZero();
    assertThat(r.stdout()).contains("张三", "PatientName", "Modality", "共 3 条");
  }

  @Test
  void maxResultsAndBadKeySyntax() {
    var r = CliHarness.run("find", node(), "--level", "MWL", "--max-results", "1", "--format", "json");
    assertThat(r.stdoutJson().at("/result/count").asInt()).isEqualTo(1);
    assertThat(r.stdoutJson().at("/result/truncated").asBoolean()).isTrue();
    var bad = CliHarness.run("find", node(), "--level", "MWL", "-k", "Modality", "--format", "json");
    assertThat(bad.exitCode()).isEqualTo(2);
    assertThat(bad.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }

  @Test
  void unsupportedSopClassIsAssociationError() {
    var r = CliHarness.run("find", node(), "--level", "STUDY", "--format", "json");
    assertThat(r.exitCode()).isEqualTo(1);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("NO_ACCEPTED_PRESENTATION_CONTEXT");
    ContractAssertions.assertEnvelopeValid(r.stdoutJson());
  }
}
