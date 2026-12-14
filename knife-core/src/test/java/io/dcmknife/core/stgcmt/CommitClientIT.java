package io.dcmknife.core.stgcmt;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Commands;
import org.dcm4che3.net.Dimse;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.AbstractDicomService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(12)
class CommitClientIT {
  @TempDir Path dir;

  private static class Peer extends AbstractDicomService {
    final CountDownLatch responded = new CountDownLatch(1);
    final int status;

    Peer(int status) {
      super(UID.StorageCommitmentPushModel);
      this.status = status;
    }

    @Override
    protected void onDimseRQ(Association as, PresentationContext pc, Dimse dimse, Attributes cmd, Attributes data)
        throws IOException {
      as.writeDimseRSP(pc, Commands.mkNActionRSP(cmd, status));
      responded.countDown();
    }
  }

  private CommitClient.Response request(Peer peer, StopSignal stop) throws Exception {
    var file = TestDicom.ct().write(dir.resolve("img.dcm"));
    try (var scp = TestScp.start("PACS").withService(peer);
         var connector = new ScuConnector("SCU", Timeouts.defaults(), false, null)) {
      var node = new Node(null, "PACS", "127.0.0.1", scp.port(), false, null, null);
      return CommitClient.request(connector, node, List.of(file), 60, stop);
    }
  }

  @Test
  void actionFailureDoesNotWaitForReport() throws Exception {
    var response = request(new Peer(Status.ProcessingFailure), StopSignal.NEVER);
    assertThat(response.diagnosis().error().code()).isEqualTo("DIMSE_FAILURE");
    assertThat(response.result().actionStatus()).isEqualTo("0x0110");
    assertThat(response.result().report()).isNull();
  }

  @Test
  void stopInterruptsWaitForReport() throws Exception {
    var stop = new StopSignal();
    var peer = new Peer(Status.Success);
    var done = new CompletableFuture<CommitClient.Response>();
    Thread.ofVirtual().start(() -> {
      try {
        done.complete(request(peer, stop));
      } catch (Exception e) {
        done.completeExceptionally(e);
      }
    });
    assertThat(peer.responded.await(5, TimeUnit.SECONDS)).isTrue();
    stop.stop();
    var response = done.get(4, TimeUnit.SECONDS);
    assertThat(response.diagnosis().error().code()).isEqualTo("STOPPED");
    assertThat(response.result().report()).isNull();
  }
}
