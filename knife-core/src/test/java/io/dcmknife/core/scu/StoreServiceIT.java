package io.dcmknife.core.scu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeRef;
import io.dcmknife.core.config.NodeResolver;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.PDVInputStream;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCStoreSCP;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StoreServiceIT {
  @TempDir Path t;
  private AppPaths paths;
  private StoreService service;
  private final List<KnifeEvent> events = new CopyOnWriteArrayList<>();
  private final List<AutoCloseable> toClose = new ArrayList<>();

  @BeforeEach
  void setUp() {
    paths = AppPaths.resolve(t.resolve("home"), null);
    service = new StoreService(paths, () -> new ScuConnector("DCMKNIFE", Timeouts.defaults(), false, null));
  }

  @AfterEach
  void tearDown() throws Exception {
    for (AutoCloseable c : toClose) {
      c.close();
    }
  }

  private StorageScp receiver(Set<String> tss, Integer status) {
    var scp = new StorageScp(new StorageScpOptions("RECV", "127.0.0.1", 0, t.resolve("recv"), Set.of(),
        Set.of(), tss, status), e -> { }, null);
    scp.start();
    toClose.add(scp::stop);
    return scp;
  }

  private static Node node(int port) {
    return new Node(null, "RECV", "127.0.0.1", port, false, null, null);
  }

  private Path dicomDir(String name, int n) {
    Path dir = t.resolve(name);
    String study = TestDicom.newUid();
    for (int i = 0; i < n; i++) {
      TestDicom.ct().study(study).write(dir.resolve(String.format("%03d.dcm", i)));
    }
    return dir;
  }

  private long countFiles(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return 0;
    }
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(p -> p.toString().endsWith(".dcm")).count();
    }
  }

  @Test
  void sendsDirectoryWithMixedFiles() throws Exception { // Review Focus 3、4
    var scp = receiver(Set.of(), null);
    Path dir = dicomDir("影像 数据", 5);
    Files.writeString(dir.resolve("readme.txt"), "hi");
    TestDicom.writeDicomdir(dir.resolve("DICOMDIR"));
    var r = service.run(new StoreRequest(node(scp.port()), List.of(dir), 1, null, null), events::add);
    assertThat(r.succeeded()).isEqualTo(5);
    assertThat(r.skipped()).isEqualTo(2);
    assertThat(r.failed()).isZero();
    assertThat(r.notSent()).isZero();
    assertThat(r.total()).isEqualTo(7);
    assertThat(r.jobId()).isNotBlank();
    assertThat(r.associations()).hasSize(1);
    assertThat(countFiles(t.resolve("recv"))).isEqualTo(5);
    assertThat(events).filteredOn(e -> e.event().equals("file_result")).hasSize(7);
    assertThat(events).filteredOn(e -> e.event().equals("association")).hasSize(1);
    assertThat(events.getLast().event()).isEqualTo("progress");
  }

  @Test
  void failureStatusReportedPerFile() {
    var scp = receiver(Set.of(), 0xA700);
    var r = service.run(new StoreRequest(node(scp.port()), List.of(dicomDir("in", 5)), 1, null, null),
        events::add);
    assertThat(r.failed()).isEqualTo(5);
    assertThat(r.failures().get(0).status()).isEqualTo("0xA700");
    assertThat(r.failures().get(0).message()).contains("存储空间");
    assertThat(r.failures().get(0).result()).isEqualTo("FAILED");
  }

  @Test
  void connectionFailureMarksBatchFailed() {
    var r = service.run(new StoreRequest(node(TestScp.freePort()), List.of(dicomDir("in", 3)), 1, null, null),
        events::add);
    assertThat(r.failed()).isEqualTo(3);
    assertThat(r.failures()).allSatisfy(f -> assertThat(f.code()).isEqualTo("CONNECTION_REFUSED"));
  }

  /** 收到第 3 个文件后中止关联（Review Focus 5）。 */
  static final class AbortingStore extends BasicCStoreSCP {
    final AtomicInteger received = new AtomicInteger();

    AbortingStore() {
      super("*");
    }

    @Override
    protected void store(Association as, PresentationContext pc, Attributes rq, PDVInputStream data,
        Attributes rsp) throws IOException {
      data.skipAll();
      if (received.incrementAndGet() >= 3) {
        as.abort();
      }
    }
  }

  @Test
  void peerAbortMidBatchMarksRestNotSentAndResumeCompletes() throws Exception {
    Path dir10 = dicomDir("ten", 10);
    StoreResult r1;
    try (var aborting = TestScp.start("RECV").withService(new AbortingStore())) {
      r1 = service.run(new StoreRequest(new Node(null, "RECV", "127.0.0.1", aborting.port(), false, null, null),
          List.of(dir10), 1, null, null), events::add);
    }
    assertThat(r1.succeeded()).isBetween(2, 3);
    assertThat(r1.failed()).isLessThanOrEqualTo(1);
    assertThat(r1.notSent() + r1.failed()).isEqualTo(10 - r1.succeeded());
    assertThat(r1.notSent()).isPositive();

    var scp = receiver(Set.of(), null);
    var r2 = service.run(new StoreRequest(node(scp.port()), List.of(), 1, r1.jobId(), null), events::add);
    assertThat(r2.jobId()).isEqualTo(r1.jobId());
    assertThat(r2.total()).isEqualTo(10 - r1.succeeded());
    assertThat(r2.failed() + r2.notSent()).isZero();
    assertThat(countFiles(t.resolve("recv"))).isEqualTo(10 - r1.succeeded());
  }

  @Test
  void resumeWithoutNodeUsesJobNode() {
    var scp = receiver(Set.of(), null);
    var r1 = service.run(new StoreRequest(node(scp.port()), List.of(dicomDir("in", 2)), 1, null, null),
        events::add);
    var r2 = service.run(new StoreRequest(null, List.of(), 1, r1.jobId(), null), events::add);
    assertThat(r2.total()).isZero();
    assertThat(r2.node().port()).isEqualTo(scp.port());
  }

  @Test
  void productionNodeNeedsConfirmEvenViaAdHocAddress() { // Review Focus 1
    var scp = receiver(Set.of(), null);
    new NodeStore(paths).add(new Node("prod-pacs", "RECV", "127.0.0.1", scp.port(), true, null, null), false);
    Node n = new NodeResolver(new NodeStore(paths)).resolve(NodeRef.parse("X@127.0.0.1:" + scp.port()));
    List<Path> inputs = List.of(dicomDir("in", 1));
    assertThatThrownBy(() -> service.run(new StoreRequest(n, inputs, 1, null, null), events::add))
        .extracting("code").isEqualTo(ErrorCode.CONFIRMATION_REQUIRED);
    assertThatThrownBy(() -> service.run(new StoreRequest(n, inputs, 1, null, "other"), events::add))
        .extracting("code").isEqualTo(ErrorCode.PRODUCTION_CONFIRMATION_MISMATCH);
    assertThat(service.run(new StoreRequest(n, inputs, 1, null, "prod-pacs"), events::add).succeeded())
        .isPositive();
  }

  @Test
  void transcodesUncompressedWhenPeerAcceptsOnlyImplicit() throws Exception {
    var scp = receiver(Set.of(UID.ImplicitVRLittleEndian), null);
    var r = service.run(new StoreRequest(node(scp.port()), List.of(dicomDir("in", 2)), 1, null, null),
        events::add);
    assertThat(r.succeeded()).isEqualTo(2);
    try (Stream<Path> s = Files.walk(t.resolve("recv"))) {
      Path received = s.filter(p -> p.toString().endsWith(".dcm")).findFirst().orElseThrow();
      assertThat(TestDicom.readFmi(received).getString(Tag.TransferSyntaxUID)).isEqualTo(UID.ImplicitVRLittleEndian);
      assertThat(TestDicom.read(received).getBytes(Tag.PixelData)).hasSize(128);
    }
  }

  @Test
  void parallelWorkersSendEverything() throws Exception {
    var scp = receiver(Set.of(), null);
    var r = service.run(new StoreRequest(node(scp.port()), List.of(dicomDir("in", 9)), 3, null, null),
        events::add);
    assertThat(r.succeeded()).isEqualTo(9);
    assertThat(r.associations()).hasSize(3);
    assertThat(countFiles(t.resolve("recv"))).isEqualTo(9);
  }
}
