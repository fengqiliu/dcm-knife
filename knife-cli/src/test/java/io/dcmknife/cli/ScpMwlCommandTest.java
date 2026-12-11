package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestFinder;
import java.nio.file.Path;
import java.time.Duration;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.UID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ScpMwlCommandTest {
  @Test
  void missingDataFileHintsInitSample() {
    var r = CliHarness.run("scp", "mwl", "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("FILE_NOT_FOUND");
    assertThat(r.stdoutJson().at("/error/hint").asText()).contains("--init-sample");
  }

  @Test
  void initSampleWritesAndExits(@TempDir Path d) {
    var h = CliHarness.withHome(d.resolve("home"));
    var r = h.run("scp", "mwl", "--init-sample", "--format", "json");
    assertThat(r.exitCode()).isZero();
    ContractAssertions.assertValid("scp", r.stdoutJson());
    assertThat(d.resolve("home/data/mwl/worklist.json")).exists();
  }

  @Test
  void servesQueriesWithJsonlEvents(@TempDir Path d) throws Exception {
    var h = CliHarness.withHome(d.resolve("home"));
    h.run("scp", "mwl", "--init-sample");
    var proc = h.runAsync("scp", "mwl", "--port", "0", "--bind", "127.0.0.1", "--max-associations", "1",
        "--format", "jsonl");
    int port = proc.awaitEvent("scp_started").path("port").asInt();
    var results = TestFinder.find(port, "DCMKNIFE", UID.ModalityWorklistInformationModelFind, new Attributes());
    assertThat(results).hasSize(3);
    var r = proc.await(Duration.ofSeconds(20));
    assertThat(r.exitCode()).isZero();
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("scp", l));
    assertThat(lines).anySatisfy(l -> {
      assertThat(l.path("event").asText()).isEqualTo("mwl_query");
      assertThat(l.path("matches").asInt()).isEqualTo(3);
    });
    ContractAssertions.assertValid("scp", r.lastJsonLine());
    assertThat(r.lastJsonLine().at("/result/exitReason").asText()).isEqualTo("MAX_ASSOCIATIONS");
  }
}
