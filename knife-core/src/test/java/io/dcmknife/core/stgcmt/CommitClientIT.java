package io.dcmknife.core.stgcmt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import java.net.ServerSocket;
import java.time.Duration;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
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
    volatile boolean dropAfterResponse;
    volatile String transactionUid;

    Peer(int status) {
      super(UID.StorageCommitmentPushModel);
      this.status = status;
    }

    @Override
    protected void onDimseRQ(Association as, PresentationContext pc, Dimse dimse, Attributes cmd, Attributes data)
        throws IOException {
      transactionUid = data.getString(Tag.TransactionUID);
      as.writeDimseRSP(pc, Commands.mkNActionRSP(cmd, status));
      if (dropAfterResponse) as.abort();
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

  private static Node local(int port, String aet) {
    return new Node(null, aet, "127.0.0.1", port, false, null, null);
  }

  @Test
  void reportOnNewAssociationIsReceivedOnListenPort() throws Exception {
    var file = TestDicom.ct().write(dir.resolve("img.dcm"));
    int listen = TestScp.freePort();
    var options = new CommitOptions(true, CommitOptions.ReplyMode.NEW, null, listen, null, null);
    var pacs = new StorageScp(new StorageScpOptions("PACS", "127.0.0.1", 0, dir.resolve("recv"), null, null, null,
        null, options), e -> { }, null);
    pacs.start();
    try (var connector = new ScuConnector("SCU", Timeouts.defaults(), false, null)) {
      var stored = new io.dcmknife.core.scu.StoreService(io.dcmknife.core.config.AppPaths.resolve(dir.resolve("home"), null),
          () -> new ScuConnector("SCU", Timeouts.defaults(), false, null))
          .run(new io.dcmknife.core.scu.StoreRequest(local(pacs.port(), "PACS"), List.of(file), 1, null, null),
              io.dcmknife.core.event.EventSink.NOOP);
      assertThat(stored.succeeded()).isOne();
      var response = CommitClient.request(connector, local(pacs.port(), "PACS"), List.of(file), 10, listen,
          StopSignal.NEVER, io.dcmknife.core.event.EventSink.NOOP);
      assertThat(response.diagnosis().error()).as(String.valueOf(response.diagnosis().error())).isNull();
      assertThat(response.result().reportVia()).isEqualTo("new");
      assertThat(response.result().reportFrom()).startsWith("PACS@");
      assertThat(response.result().listenPort()).isEqualTo(listen);
      assertThat(response.result().report().succeeded()).isOne();
    } finally {
      pacs.stop();
    }
  }

  @Test
  void staleReportIsIgnoredAndClosedOriginalKeepsWaiting() throws Exception {
    var file = TestDicom.ct().write(dir.resolve("img.dcm"));
    var item = new CommitItem(org.dcm4che3.data.UID.CTImageStorage, TestDicom.read(file).getString(Tag.SOPInstanceUID));
    int listen = TestScp.freePort();
    var peer = new Peer(Status.Success);
    peer.dropAfterResponse = true;
    try (var scp = TestScp.start("PACS").withService(peer);
         var connector = new ScuConnector("SCU", Timeouts.defaults(), false, null)) {
      var done = new CompletableFuture<CommitClient.Response>();
      Thread.ofVirtual().start(() -> {
        try {
          done.complete(CommitClient.request(connector, local(scp.port(), "PACS"), List.of(file), 10, listen,
              StopSignal.NEVER, io.dcmknife.core.event.EventSink.NOOP));
        } catch (RuntimeException e) {
          done.completeExceptionally(e);
        }
      });
      assertThat(peer.responded.await(5, TimeUnit.SECONDS)).isTrue();
      var sender = new ReportSender("PACS", null, null);
      var outcome = new CommitOutcome(List.of(item), List.of());
      assertThat(sender.send(local(listen, "SCU"), "1.2.3.999", outcome).ok()).isFalse();
      assertThat(done).isNotDone();
      assertThat(sender.send(local(listen, "SCU"), peer.transactionUid, outcome).ok()).isTrue();
      var response = done.get(5, TimeUnit.SECONDS);
      assertThat(response.result().reportVia()).isEqualTo("new");
      assertThat(response.result().report().succeeded()).isOne();
    }
  }

  @Test
  void busyListenPortFailsBeforeAction() throws Exception {
    var file = TestDicom.ct().write(dir.resolve("img.dcm"));
    var peer = new Peer(Status.Success);
    try (var busy = new ServerSocket(0);
         var scp = TestScp.start("PACS").withService(peer);
         var connector = new ScuConnector("SCU", Timeouts.defaults(), false, null)) {
      assertThatThrownBy(() -> CommitClient.request(connector, local(scp.port(), "PACS"), List.of(file), 10,
          busy.getLocalPort(), StopSignal.NEVER, io.dcmknife.core.event.EventSink.NOOP))
          .isInstanceOf(KnifeException.class).hasMessageContaining(String.valueOf(busy.getLocalPort()));
      assertThat(peer.responded.getCount()).isOne();
    }
  }
}
