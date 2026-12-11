package io.dcmknife.core.scu;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.PDVInputStream;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCStoreSCP;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 规模测试：10 万个文件，中途中止后续传。用 mvn -Pscale 运行（堆上限 256 MB）。 */
@Tag("scale")
class StoreScaleIT {
  static final int FILES = Integer.getInteger("scale.files", 100_000);

  /** 只计数、不落盘的接收端；收到 abortAt 个文件后中止关联（0 表示不中止）。 */
  static final class CountingStore extends BasicCStoreSCP {
    final AtomicInteger received = new AtomicInteger();
    final int abortAt;

    CountingStore(int abortAt) {
      super("*");
      this.abortAt = abortAt;
    }

    @Override
    protected void store(Association as, PresentationContext pc, Attributes rq, PDVInputStream data,
        Attributes rsp) throws IOException {
      data.skipAll();
      if (received.incrementAndGet() == abortAt) {
        as.abort();
      }
    }
  }

  @Test
  void hundredThousandFilesWithResume(@TempDir Path t) {
    long t0 = System.nanoTime();
    Path dir = t.resolve("scale");
    String study = TestDicom.newUid();
    var template = TestDicom.ct().study(study);
    for (int i = 0; i < FILES; i++) {
      template.sop(TestDicom.newUid()).write(dir.resolve(String.format("%03d/%06d.dcm", i / 1000, i)));
    }
    long generated = System.nanoTime();
    var service = new StoreService(AppPaths.resolve(t.resolve("home"), null),
        () -> new ScuConnector("DCMKNIFE", Timeouts.defaults(), false, null));

    StoreResult first;
    try (var scp = TestScp.start("RECV").withService(new CountingStore(FILES / 2))) {
      first = service.run(new StoreRequest(new Node(null, "RECV", "127.0.0.1", scp.port(), false, null, null),
          List.of(dir), 1, null, null), e -> { });
    }
    assertThat(first.notSent()).isPositive();
    StoreResult second;
    try (var scp = TestScp.start("RECV").withService(new CountingStore(0))) {
      second = service.run(new StoreRequest(new Node(null, "RECV", "127.0.0.1", scp.port(), false, null, null),
          List.of(), 1, first.jobId(), null), e -> { });
    }
    long done = System.nanoTime();
    assertThat(second.notSent()).isZero();
    assertThat(second.failed()).isZero();
    assertThat(first.succeeded() + second.succeeded()).isEqualTo(FILES);
    System.out.printf("规模测试：%d 个文件，生成 %d 秒，发送+续传 %d 秒%n", FILES,
        (generated - t0) / 1_000_000_000L, (done - generated) / 1_000_000_000L);
  }
}
