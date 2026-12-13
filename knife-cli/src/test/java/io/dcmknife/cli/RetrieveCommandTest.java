package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestRetrieveScp;
import io.dcmknife.testing.TestScp;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.TransferCapability;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class RetrieveCommandTest {
  @TempDir Path t;
  private TestRetrieveScp pacs;
  private StorageScp dest;

  @AfterEach
  void stop() {
    if (pacs != null) {
      pacs.close();
    }
    if (dest != null) {
      dest.stop();
    }
  }

  private List<Path> files(int n) {
    return IntStream.range(0, n)
        .mapToObj(i -> TestDicom.ct().patient("张三", "P1").study("1.2.3.4").write(t.resolve("src/f" + i + ".dcm")))
        .toList();
  }

  private String startPacs(List<Path> files, boolean withDest) {
    Map<String, Node> destinations = Map.of();
    if (withDest) {
      dest = new StorageScp(new StorageScpOptions("DEST", "127.0.0.1", 0, t.resolve("recv"), Set.of(), Set.of(),
          Set.of(), null), e -> { }, null);
      dest.start();
      destinations = Map.of("DEST", new Node(null, "DEST", "127.0.0.1", dest.port(), false, null, null));
    }
    pacs = TestRetrieveScp.start("PACS", files, destinations);
    return "PACS@127.0.0.1:" + pacs.port();
  }

  private static long count(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return 0;
    }
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(p -> p.toString().endsWith(".dcm")).count();
    }
  }

  @Test
  void contracts() throws Exception {
    String node = startPacs(files(3), true);
    var move = CliHarness.run("move", node, "--dest", "DEST", "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4",
        "--format", "json");
    assertThat(move.exitCode()).isZero();
    ContractAssertions.assertValid("move", move.stdoutJson());
    assertThat(move.stdoutJson().at("/result/completed").asInt()).isEqualTo(3);
    assertThat(move.stdoutJson().at("/diagnosis/outcome").asText()).isEqualTo("ESTABLISHED");
    assertThat(count(t.resolve("recv"))).isEqualTo(3);

    Path out = t.resolve("out");
    var get = CliHarness.run("get", node, "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4", "-o", out.toString(),
        "--format", "json");
    assertThat(get.exitCode()).isZero();
    ContractAssertions.assertValid("get", get.stdoutJson());
    assertThat(get.stdoutJson().at("/result/completed").asInt()).isEqualTo(3);
    assertThat(get.stdoutJson().at("/result/storedFiles").size()).isEqualTo(3);
    assertThat(count(out)).isEqualTo(3);
  }

  @Test
  void getReportsRejectedQueryRetrieveContextWhenStorageWasAccepted() {
    var storage = new TransferCapability(null, UID.CTImageStorage, TransferCapability.Role.SCU,
        UID.ImplicitVRLittleEndian);
    try (var peer = TestScp.start("PACS", storage)) {
      var run = CliHarness.run("get", "PACS@127.0.0.1:" + peer.port(), "--level", "STUDY", "-k",
          "StudyInstanceUID=1.2.3.4", "--format", "json");
      var response = run.stdoutJson();
      ContractAssertions.assertValid("get", response);
      assertThat(response.at("/diagnosis/presentationContexts")).anySatisfy(pc -> {
        assertThat(pc.path("abstractSyntax").asText()).isEqualTo(UID.CTImageStorage);
        assertThat(pc.path("result").asText()).isEqualTo("ACCEPTED");
      }).anySatisfy(pc -> {
        assertThat(pc.path("abstractSyntax").asText()).isEqualTo(UID.StudyRootQueryRetrieveInformationModelGet);
        assertThat(pc.path("result").asText()).isEqualTo("ABSTRACT_SYNTAX_NOT_SUPPORTED");
      });
      assertThat(run.exitCode()).as("C-GET error: %s", response.path("error")).isEqualTo(1);
      assertThat(response.at("/error/code").asText()).isEqualTo("NO_ACCEPTED_PRESENTATION_CONTEXT");
      assertThat(response.at("/error/hint").asText()).contains("Study Root", "C-GET");
      assertThat(response.at("/diagnosis/error/code")).isEqualTo(response.at("/error/code"));
      assertThat(response.at("/result/storedFiles").size()).isZero();
    }
  }

  @Test
  void getJsonlEmitsFileStoredEvents() {
    String node = startPacs(files(2), false);
    var r = CliHarness.run("get", node, "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4", "-o",
        t.resolve("out").toString(), "--format", "jsonl");
    assertThat(r.exitCode()).isZero();
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("get", l));
    assertThat(lines.stream().filter(l -> l.path("event").asText().equals("file_stored"))).hasSize(2);
    ContractAssertions.assertValid("get", r.lastJsonLine());
  }

  @Test
  void getDefaultsToRetrievedDirUnderHome() throws Exception {
    String node = startPacs(files(1), false);
    var h = CliHarness.withHome(t.resolve("home"));
    var r = h.run("get", node, "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4", "--format", "json");
    assertThat(r.exitCode()).isZero();
    assertThat(Path.of(r.stdoutJson().at("/result/storedFiles/0").asText()))
        .startsWith(t.resolve("home").resolve("data/retrieved"));
  }

  @Test
  void moveUnknownDestinationIsDimseFailureWithHint() {
    String node = startPacs(files(1), false);
    var r = CliHarness.run("move", node, "--dest", "NOPE", "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4",
        "--format", "json");
    assertThat(r.exitCode()).isEqualTo(1);
    var j = r.stdoutJson();
    assertThat(j.at("/error/code").asText()).isEqualTo("DIMSE_FAILURE");
    assertThat(j.at("/error/hint").asText()).contains("目标 AE");
    assertThat(j.at("/result/finalStatus/hex").asText()).isEqualTo("0xA801");
    ContractAssertions.assertValid("move", j);
  }

  @Test
  void getWithUnlistedSopClassIsPartialFailure() {
    String privateClass = "1.2.826.0.1.3680043.10.1234.999.1";
    Path priv = TestDicom.ct().patient("张三", "P1").study("1.2.3.4").set(Tag.SOPClassUID, VR.UI, privateClass)
        .write(t.resolve("src/p.dcm"));
    String node = startPacs(List.of(files(1).getFirst(), priv), false);
    var r = CliHarness.run("get", node, "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4", "-o",
        t.resolve("out").toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(1);
    var j = r.stdoutJson();
    assertThat(j.at("/error/code").asText()).isEqualTo("PARTIAL_FAILURE");
    assertThat(j.at("/error/hint").asText()).contains("--sop-class");
    assertThat(j.at("/result/completed").asInt()).isEqualTo(1);
    assertThat(j.at("/result/failed").asInt()).isEqualTo(1);
    assertThat(j.at("/result/finalStatus/hex").asText()).isEqualTo("0xA702");
    assertThat(j.at("/result/failedSopInstanceUids").size()).isEqualTo(1);
    ContractAssertions.assertValid("get", j);

    var ok = CliHarness.run("get", node, "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4", "-o",
        t.resolve("out2").toString(), "--sop-class", privateClass, "--format", "json");
    assertThat(ok.exitCode()).isZero();
    assertThat(ok.stdoutJson().at("/result/completed").asInt()).isEqualTo(2);
  }

  @Test
  void getWhereEverySubOperationFailsIsDimseFailure() {
    Path priv = TestDicom.ct().patient("张三", "P1").study("1.2.3.4")
        .set(Tag.SOPClassUID, VR.UI, "1.2.826.0.1.3680043.10.1234.999.1").write(t.resolve("src/p.dcm"));
    String node = startPacs(List.of(priv), false);
    var r = CliHarness.run("get", node, "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4", "-o",
        t.resolve("out").toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(1);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("DIMSE_FAILURE");
    assertThat(r.stdoutJson().at("/error/hint").asText()).contains("--sop-class");
    assertThat(r.stdoutJson().at("/result/failed").asInt()).isEqualTo(1);
  }

  @Test
  void moveToProductionNeedsConfirmationExit3() {
    String node = startPacs(files(1), true);
    var h = CliHarness.withHome(t.resolve("home"));
    h.run("node", "add", "prod", node, "--production");
    var denied = h.run("move", "prod", "--dest", "DEST", "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4",
        "--format", "json");
    assertThat(denied.exitCode()).isEqualTo(3);
    assertThat(denied.stdoutJson().at("/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
    var ok = h.run("move", "prod", "--dest", "DEST", "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4",
        "--confirm-production", "prod", "--format", "json");
    assertThat(ok.exitCode()).isZero();
  }

  @Test
  void moveViaAliasAtProductionAddressNeedsConfirmation() {
    String node = startPacs(files(1), true);
    var h = CliHarness.withHome(t.resolve("home"));
    h.run("node", "add", "prod", node, "--production");
    h.run("node", "add", "alias", node);
    var denied = h.run("move", "alias", "--dest", "DEST", "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4",
        "--format", "json");
    assertThat(denied.exitCode()).isEqualTo(3);
    assertThat(denied.stdoutJson().at("/error/message").asText()).endsWith("--confirm-production prod");
    var ok = h.run("move", "alias", "--dest", "DEST", "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4",
        "--confirm-production", "prod", "--format", "json");
    assertThat(ok.exitCode()).isZero();
  }

  @Test
  void argumentErrorsExit2() {
    var noLevel = CliHarness.run("move", "PACS@127.0.0.1:104", "--dest", "DEST", "--format", "json");
    assertThat(noLevel.exitCode()).isEqualTo(2);
    var patient = CliHarness.run("get", "PACS@127.0.0.1:104", "--level", "PATIENT", "--format", "json");
    assertThat(patient.exitCode()).isEqualTo(2);
    assertThat(patient.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
    var badKey = CliHarness.run("get", "PACS@127.0.0.1:104", "--level", "STUDY", "-k", "StudyInstanceUID",
        "--format", "json");
    assertThat(badKey.exitCode()).isEqualTo(2);
  }

  @Test
  void textOutputIsChinese() {
    String node = startPacs(files(2), true);
    var r = CliHarness.run("move", node, "--dest", "DEST", "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4");
    assertThat(r.exitCode()).isZero();
    assertThat(r.stdout()).contains("完成 2", "失败 0", "0x0000");
  }
}
