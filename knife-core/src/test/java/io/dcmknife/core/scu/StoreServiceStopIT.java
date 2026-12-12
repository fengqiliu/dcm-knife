package io.dcmknife.core.scu;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StoreServiceStopIT {
  @TempDir Path t;

  @Test
  void stopMarksRemainingNotSentAndResumeSendsTheRest() throws Exception {
    var paths = AppPaths.resolve(t.resolve("home"), null);
    var service = new StoreService(paths, () -> new ScuConnector("DCMKNIFE", Timeouts.defaults(), false, null));
    var scp = new StorageScp(new StorageScpOptions("RECV", "127.0.0.1", 0, t.resolve("recv"), Set.of(), Set.of(),
        Set.of(), null), e -> { }, null);
    scp.start();
    try {
      Path dir = t.resolve("in");
      String study = TestDicom.newUid();
      for (int i = 0; i < 20; i++) {
        TestDicom.ct().study(study).write(dir.resolve(String.format("%03d.dcm", i)));
      }
      Node node = new Node(null, "RECV", "127.0.0.1", scp.port(), false, null, null);
      var stop = new StopSignal();
      var results = new AtomicInteger();

      StoreResult first = service.run(new StoreRequest(node, List.of(dir), 1, null, null), e -> {
        if (e.event().equals("file_result") && results.incrementAndGet() == 5) {
          stop.stop();
        }
      }, stop);

      assertThat(first.succeeded()).isBetween(5, 6);
      assertThat(first.succeeded() + first.notSent()).isEqualTo(20);
      assertThat(first.failures()).noneMatch(r -> r.result().equals(ItemResult.NOT_SENT));
      assertThat(received()).isEqualTo(first.succeeded());

      StoreResult second = service.run(new StoreRequest(node, List.of(), 1, first.jobId(), null),
          (KnifeEvent e) -> { });

      assertThat(second.succeeded()).isEqualTo(20 - first.succeeded());
      assertThat(received()).isEqualTo(20);
    } finally {
      scp.stop();
    }
  }

  @Test
  void stopBeforeSendingRecordsNoPerFileResultsAndResumeSendsAll() throws Exception {
    var paths = AppPaths.resolve(t.resolve("home"), null);
    var service = new StoreService(paths, () -> new ScuConnector("DCMKNIFE", Timeouts.defaults(), false, null));
    var scp = new StorageScp(new StorageScpOptions("RECV", "127.0.0.1", 0, t.resolve("recv"), Set.of(), Set.of(),
        Set.of(), null), e -> { }, null);
    scp.start();
    try {
      Path dir = t.resolve("in");
      for (int i = 0; i < 20; i++) {
        TestDicom.ct().write(dir.resolve(String.format("%03d.dcm", i)));
      }
      Node node = new Node(null, "RECV", "127.0.0.1", scp.port(), false, null, null);
      var stop = new StopSignal();
      stop.stop();
      var events = new java.util.ArrayList<KnifeEvent>();

      StoreResult first = service.run(new StoreRequest(node, List.of(dir), 1, null, null), events::add, stop);

      assertThat(first.succeeded()).isZero();
      assertThat(first.notSent()).isEqualTo(20);
      assertThat(first.jobId()).isNotBlank();
      assertThat(events).noneMatch(e -> e.event().equals("file_result"));
      assertThat(received()).isZero();

      StoreResult second = service.run(new StoreRequest(node, List.of(), 1, first.jobId(), null), e -> { });
      assertThat(second.succeeded()).isEqualTo(20);
    } finally {
      scp.stop();
    }
  }

  private long received() throws Exception {
    if (!Files.exists(t.resolve("recv"))) {
      return 0;
    }
    try (Stream<Path> files = Files.walk(t.resolve("recv"))) {
      return files.filter(Files::isRegularFile).count();
    }
  }
}
