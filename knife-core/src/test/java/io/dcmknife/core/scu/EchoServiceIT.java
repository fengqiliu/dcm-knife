package io.dcmknife.core.scu;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.AssociationReport.Outcome;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.testing.TestScp;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EchoServiceIT {
  @TempDir Path temp;

  private ScuConnector connector(boolean verbose) {
    return new ScuConnector("DCMKNIFE", Timeouts.defaults(), verbose,
        new DiagnosisStore(AppPaths.resolve(temp.resolve("home"), null)));
  }

  private static Node node(String aet, int port) {
    return new Node(null, aet, "127.0.0.1", port, false, null, null);
  }

  private List<Path> listJson() throws IOException {
    Path dir = AppPaths.resolve(temp.resolve("home"), null).diagnosis();
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(p -> p.toString().endsWith(".json")).toList();
    }
  }

  @Test
  void echoOk() {
    try (var scp = TestScp.start("ECHOSCP").withEcho(); var c = connector(false)) {
      var r = new EchoService().echo(c, node("ECHOSCP", scp.port()));
      assertThat(r.ok()).isTrue();
      assertThat(r.error()).isNull();
      assertThat(r.status().hex()).isEqualTo("0x0000");
      assertThat(r.report().outcome()).isEqualTo(Outcome.ESTABLISHED);
      assertThat(r.report().presentationContexts().get(0).result()).isEqualTo("ACCEPTED");
      assertThat(r.report().timings().totalMs()).isNotNegative();
      assertThat(r.report().timings().releaseMs()).isNotNull();
    }
  }

  @Test
  void wrongCalledAe() {
    try (var scp = TestScp.start("ECHOSCP").withEcho(); var c = connector(false)) {
      var r = new EchoService().echo(c, node("WRONG", scp.port()));
      assertThat(r.ok()).isFalse();
      assertThat(r.error().code()).isEqualTo("ASSOC_REJECTED_CALLED_AE");
      assertThat(r.report().outcome()).isEqualTo(Outcome.REJECTED);
    }
  }

  @Test
  void rejectedCallingAe() {
    try (var scp = TestScp.start("ECHOSCP").withEcho().rejectCallingAe("DCMKNIFE"); var c = connector(false)) {
      var r = new EchoService().echo(c, node("ECHOSCP", scp.port()));
      assertThat(r.error().code()).isEqualTo("ASSOC_REJECTED_CALLING_AE");
    }
  }

  @Test
  void closedPort() {
    try (var c = connector(false)) {
      var r = new EchoService().echo(c, node("X", TestScp.freePort()));
      assertThat(r.ok()).isFalse();
      assertThat(r.error().code()).isEqualTo("CONNECTION_REFUSED");
      assertThat(r.report().outcome()).isEqualTo(Outcome.FAILED);
    }
  }

  @Test
  void noEchoServiceMeansDimseFailureOrNoPc() {
    try (var scp = TestScp.start("ECHOSCP"); var c = connector(false)) {
      var r = new EchoService().echo(c, node("ECHOSCP", scp.port()));
      assertThat(r.ok()).isFalse();
      assertThat(r.error().code()).isEqualTo("DIMSE_FAILURE");
      assertThat(r.status().hex()).isNotEqualTo("0x0000");
    }
  }

  @Test
  void reportSavedEvenOnFailure() throws IOException {
    try (var c = connector(false)) {
      new EchoService().echo(c, node("X", TestScp.freePort()));
    }
    assertThat(listJson()).hasSize(1);
  }

  @Test
  void reportSavedOnSuccess() throws IOException {
    try (var scp = TestScp.start("ECHOSCP").withEcho(); var c = connector(false)) {
      new EchoService().echo(c, node("ECHOSCP", scp.port()));
    }
    assertThat(listJson()).hasSize(1);
  }

  @Test
  void verboseCollectsPduLog() {
    try (var scp = TestScp.start("ECHOSCP").withEcho(); var c = connector(true)) {
      var r = new EchoService().echo(c, node("ECHOSCP", scp.port()));
      assertThat(r.report().pduLog()).anyMatch(l -> l.contains("A-ASSOCIATE-RQ"));
    }
  }
}
