package io.dcmknife.core.scu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.AssociationFailure;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.testing.TestScp;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Dimse;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.AbstractDicomService;
import org.dcm4che3.net.service.BasicCGetSCP;
import org.dcm4che3.net.service.RetrieveTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** 进程内调用方停止时，网络操作不必等到超时：连接中、等待响应中、C-CANCEL 被对方忽略时都能尽快结束。 */
class ScuStopIT {
  /** 所有超时都很长：测试结束得快只能是因为停止。 */
  private static final Timeouts LONG = new Timeouts(30_000, 60_000, 60_000, 60_000, 2_000);

  @TempDir Path t;

  private static Node node(int port) {
    return new Node(null, "PACS", "127.0.0.1", port, false, null, null);
  }

  private static void stopLater(StopSignal stop, long ms) {
    Thread.ofVirtual().start(() -> {
      try {
        Thread.sleep(ms);
      } catch (InterruptedException e) {
        return;
      }
      stop.stop();
    });
  }

  /** 接受 TCP 连接但从不回应关联请求的对端。 */
  private static final class SilentSocket implements AutoCloseable {
    final ServerSocket server = new ServerSocket(0);
    final List<Socket> accepted = new CopyOnWriteArrayList<>();

    SilentSocket() throws IOException {
      Thread.ofVirtual().start(() -> {
        try {
          while (true) {
            accepted.add(server.accept());
          }
        } catch (IOException e) {
          // 关闭
        }
      });
    }

    int port() {
      return server.getLocalPort();
    }

    @Override
    public void close() throws IOException {
      server.close();
      for (Socket s : accepted) {
        s.close();
      }
    }
  }

  /** 接受关联、收到请求后从不响应的服务。 */
  private static final class Silent extends AbstractDicomService {
    final CountDownLatch received = new CountDownLatch(1);

    Silent(String... sopClasses) {
      super(sopClasses);
    }

    @Override
    protected void onDimseRQ(Association as, PresentationContext pc, Dimse dimse, Attributes cmd,
        Attributes data) {
      received.countDown();
    }
  }

  @Test
  @Timeout(10)
  void stopDuringConnectReturnsStopped() throws Exception {
    try (var peer = new SilentSocket(); var connector = new ScuConnector("DCMKNIFE", LONG, false, null)) {
      var stop = new StopSignal();
      stopLater(stop, 300);
      var rq = new AAssociateRQ();
      rq.addPresentationContext(new PresentationContext(1, UID.Verification, UID.ImplicitVRLittleEndian));
      assertThatThrownBy(() -> connector.connect(node(peer.port()), rq, stop))
          .isInstanceOfSatisfying(AssociationFailure.class, f -> {
            assertThat(f.error().code()).isEqualTo("STOPPED");
            assertThat(f.report()).isNotNull();
          });
    }
  }

  @Test
  @Timeout(10)
  void echoStopDuringConnect() throws Exception {
    try (var peer = new SilentSocket(); var connector = new ScuConnector("DCMKNIFE", LONG, false, null)) {
      var stop = new StopSignal();
      stopLater(stop, 300);
      var r = new EchoService(stop).echo(connector, node(peer.port()));
      assertThat(r.ok()).isFalse();
      assertThat(r.error().code()).isEqualTo("STOPPED");
    }
  }

  @Test
  @Timeout(10)
  void echoStopAbortsTheAssociation() throws Exception {
    var silent = new Silent(UID.Verification);
    try (var scp = TestScp.start("PACS").withService(silent);
        var connector = new ScuConnector("DCMKNIFE", LONG, false, null)) {
      var stop = new StopSignal();
      Thread.ofVirtual().start(() -> {
        try {
          silent.received.await();
        } catch (InterruptedException e) {
          return;
        }
        stop.stop();
      });
      var r = new EchoService(stop).echo(connector, node(scp.port()));
      assertThat(r.ok()).isFalse();
      assertThat(r.error().code()).isEqualTo("STOPPED");
      assertThat(r.report()).isNotNull();
    }
  }

  @Test
  @Timeout(10)
  void findStopAbortsTheAssociation() throws Exception {
    var silent = new Silent(UID.StudyRootQueryRetrieveInformationModelFind);
    try (var scp = TestScp.start("PACS").withService(silent);
        var connector = new ScuConnector("DCMKNIFE", LONG, false, null)) {
      var stop = new StopSignal();
      Thread.ofVirtual().start(() -> {
        try {
          silent.received.await();
        } catch (InterruptedException e) {
          return;
        }
        stop.stop();
      });
      var r = new FindService(stop).find(connector,
          new FindRequest(node(scp.port()), Level.STUDY, Map.of(), List.of(), null, 10));
      assertThat(r.error().code()).isEqualTo("STOPPED");
      assertThat(r.report()).isNotNull();
    }
  }

  @Test
  @Timeout(10)
  void retrieveStopDuringConnect() throws Exception {
    try (var peer = new SilentSocket(); var connector = new ScuConnector("DCMKNIFE", LONG, false, null)) {
      var stop = new StopSignal();
      stopLater(stop, 300);
      var r = new RetrieveService(e -> { }, stop).get(connector,
          RetrieveServiceIT.request(node(peer.port()), null, t.resolve("out"), null, List.of()), e -> { });
      assertThat(r.error().code()).isEqualTo("STOPPED");
    }
  }

  @Test
  @Timeout(10)
  void ignoredCancelAbortsAfterGracePeriod() throws Exception {
    var received = new CountDownLatch(1);
    var peer = new BasicCGetSCP(UID.StudyRootQueryRetrieveInformationModelGet) {
      @Override
      protected RetrieveTask calculateMatches(Association as, PresentationContext pc, Attributes rq,
          Attributes keys) {
        return new RetrieveTask() {
          public void onCancelRQ(Association association) {}

          public void run() {
            received.countDown();
          }
        };
      }
    };
    List<KnifeEvent> events = new CopyOnWriteArrayList<>();
    try (var scp = TestScp.start("PACS").withService(peer);
        var connector = new ScuConnector("DCMKNIFE", LONG, false, null)) {
      var stop = new StopSignal();
      Thread.ofVirtual().start(() -> {
        try {
          received.await();
        } catch (InterruptedException e) {
          return;
        }
        stop.stop();
      });
      long start = System.nanoTime();
      var r = new RetrieveService(events::add, stop).withCancelGrace(Duration.ofMillis(300)).get(connector,
          RetrieveServiceIT.request(node(scp.port()), null, t.resolve("out"), null, List.of()), e -> { });
      assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)).isLessThan(5);
      assertThat(r.finalStatus()).isNull();
      assertThat(r.error().code()).isEqualTo("STOPPED");
      assertThat(events).anyMatch(e -> e.event().equals("retrieve_cancel"));
    }
  }
}
