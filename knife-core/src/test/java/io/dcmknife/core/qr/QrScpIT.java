package io.dcmknife.core.qr;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.core.scu.FindRequest;
import io.dcmknife.core.scu.FindService;
import io.dcmknife.core.scu.Level;
import io.dcmknife.core.scu.RetrieveRequest;
import io.dcmknife.core.scu.RetrieveService;
import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class QrScpIT {
  static final String STUDY = "1.2.41.1";
  static final String SERIES = STUDY + ".1";
  static final String PRIVATE_SOP_CLASS = "1.2.826.0.1.3680043.10.1234.999.1";

  @TempDir Path home;
  Path dir;
  AppPaths paths;
  QrIndex index;
  QrScp scp;
  final List<AutoCloseable> closeables = new ArrayList<>();
  final List<KnifeEvent> events = new CopyOnWriteArrayList<>();

  @BeforeEach
  void setUp() {
    paths = AppPaths.resolve(home, null);
    dir = paths.received();
    for (int i = 1; i <= 3; i++) {
      TestDicom.ct().patient("ZHANG^SAN", "P1").study(STUDY).series(SERIES).sop(SERIES + "." + i)
          .write(dir.resolve(i + ".dcm"));
    }
    index = QrIndex.open(paths.indexDb());
  }

  @AfterEach
  void tearDown() throws Exception {
    for (AutoCloseable c : closeables.reversed()) {
      c.close();
    }
    if (scp != null) {
      scp.stop();
    }
    index.close();
  }

  private QrScp start() {
    scp = new QrScp(new QrScpOptions("QRSCP", "127.0.0.1", 0, dir, Set.of()), index,
        new MoveDestinations(new NodeStore(paths)), events::add, null);
    scp.start();
    return scp;
  }

  private Node qrNode() {
    return new Node(null, "QRSCP", "127.0.0.1", scp.port(), false, null, null);
  }

  private static ScuConnector connector() {
    return new ScuConnector("DCMKNIFE", Timeouts.defaults(), false, null);
  }

  private StorageScp storage(Path recv) {
    var dest = new StorageScp(new StorageScpOptions("DEST", "127.0.0.1", 0, recv, Set.of(), Set.of(), Set.of(),
        null), e -> { }, null);
    dest.start();
    closeables.add(dest::stop);
    return dest;
  }

  private static RetrieveRequest study(Node node, String dest, Path out) {
    return new RetrieveRequest(node, Level.STUDY, Map.of(TagPath.parse("StudyInstanceUID"), STUDY), dest, out,
        null, List.of());
  }

  /** C-MOVE 的汇总事件在最终响应之后才发出，客户端收到响应时它可能还没到。 */
  private void awaitEvent(String name) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (System.nanoTime() < deadline && events.stream().noneMatch(e -> e.event().equals(name))) {
      Thread.sleep(10);
    }
  }

  private static long count(Path d) throws IOException {
    if (!Files.exists(d)) {
      return 0;
    }
    try (Stream<Path> s = Files.walk(d)) {
      return s.filter(p -> p.toString().endsWith(".dcm")).count();
    }
  }

  @Test
  void startIndexesAndEmitsProgress() {
    start();
    assertThat(events).extracting(KnifeEvent::event).containsSubsequence("index_progress", "scp_started");
    assertThat(events.stream().filter(e -> e.event().equals("scp_started")).findFirst().orElseThrow().data())
        .containsEntry("indexed", 3L);
  }

  @Test
  void stopBeforeListeningSkipsBind() {
    scp = new QrScp(new QrScpOptions("QRSCP", "127.0.0.1", 0, dir, Set.of()), index,
        new MoveDestinations(new NodeStore(paths)), events::add, null);
    scp.stop();
    scp.start();
    assertThat(scp.port()).isZero();
    assertThat(events).extracting(KnifeEvent::event).doesNotContain("scp_started");
  }

  /** Ctrl+C 发生在首次索引期间：在下一个批次结束时停止，不再监听，并照常返回 INTERRUPTED 汇总。 */
  @Test
  void runnerStopDuringIndexingReturnsInterruptedSummary() throws Exception {
    for (int i = 0; i < 3 * QrIndex.BATCH; i++) {
      TestDicom.ct().write(dir.resolve("bulk/" + i + ".dcm"));
    }
    var firstBatch = new java.util.concurrent.CountDownLatch(1);
    scp = new QrScp(new QrScpOptions("QRSCP", "127.0.0.1", 0, dir, Set.of()), index,
        new MoveDestinations(new NodeStore(paths)), e -> {
          events.add(e);
          if (e.event().equals("index_progress")) {
            firstBatch.countDown();
          }
        }, null);
    var runner = new io.dcmknife.core.scp.ScpRunner();
    var result = java.util.concurrent.CompletableFuture.supplyAsync(() -> runner.runUntil(List.of(scp),
        new io.dcmknife.core.scp.ScpExitCondition(null, null, null, java.time.Duration.ofMinutes(5)), events::add,
        new ArrayList<>()));
    assertThat(firstBatch.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

    long t0 = System.nanoTime();
    runner.stop(io.dcmknife.core.scp.ScpExitCondition.INTERRUPTED, 10_000);
    var summary = result.get(5, java.util.concurrent.TimeUnit.SECONDS);

    assertThat(java.time.Duration.ofNanos(System.nanoTime() - t0)).isLessThan(java.time.Duration.ofSeconds(5));
    assertThat(summary.exitReason()).isEqualTo(io.dcmknife.core.scp.ScpExitCondition.INTERRUPTED);
    assertThat(summary.port()).isZero();
    assertThat(events).extracting(KnifeEvent::event).doesNotContain("scp_started");
  }

  @Test
  void findAllLevelsStudyRootAndPatientRoot() {
    start();
    var find = new FindService();
    try (var c = connector()) {
      var studies = find.find(c, new FindRequest(qrNode(), Level.STUDY, Map.of(), List.of(), "study-root", 0));
      assertThat(studies.error()).isNull();
      assertThat(studies.count()).isEqualTo(1);
      var patients = find.find(c, new FindRequest(qrNode(), Level.PATIENT,
          Map.of(TagPath.parse("PatientName"), "ZHANG*"), List.of(), "patient-root", 0));
      assertThat(patients.count()).isEqualTo(1);
      var series = find.find(c, new FindRequest(qrNode(), Level.SERIES,
          Map.of(TagPath.parse("StudyInstanceUID"), STUDY), List.of(), "study-root", 0));
      assertThat(series.count()).isEqualTo(1);
      var images = find.find(c, new FindRequest(qrNode(), Level.IMAGE,
          Map.of(TagPath.parse("StudyInstanceUID"), STUDY, TagPath.parse("SeriesInstanceUID"), SERIES),
          List.of(), "study-root", 0));
      assertThat(images.count()).isEqualTo(3);
    }
    assertThat(events).extracting(KnifeEvent::event).contains("qr_query");
  }

  @Test
  void moveToStorageScpWritesFiles() throws Exception {
    Path recv = home.resolve("recv");
    var dest = storage(recv);
    new NodeStore(paths).add(new Node("dest", "DEST", "127.0.0.1", dest.port(), false, null, null), false);
    start();
    try (var c = connector()) {
      var r = new RetrieveService().move(c, study(qrNode(), "DEST", null));
      assertThat(r.error()).isNull();
      assertThat(r.completed()).isEqualTo(3);
      assertThat(r.failed()).isZero();
    }
    assertThat(count(recv)).isEqualTo(3);
    awaitEvent("qr_retrieve");
    assertThat(events).anySatisfy(e -> {
      assertThat(e.event()).isEqualTo("qr_retrieve");
      assertThat(e.data()).containsEntry("op", "C-MOVE").containsEntry("destination", "DEST")
          .containsEntry("completed", 3).containsEntry("failed", 0);
    });
  }

  /** 监听 127.0.0.1 时，发往其他地址的 C-MOVE 子关联不能也绑定在 127.0.0.1 上。 */
  @Test
  void loopbackListenerMovesToNonLoopbackDestination() throws Exception {
    String lan = java.net.NetworkInterface.networkInterfaces()
        .filter(n -> { try { return n.isUp() && !n.isLoopback(); } catch (java.net.SocketException e) { return false; } })
        .flatMap(java.net.NetworkInterface::inetAddresses)
        .filter(a -> a instanceof java.net.Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress())
        .map(java.net.InetAddress::getHostAddress).findFirst().orElse(null);
    org.junit.jupiter.api.Assumptions.assumeTrue(lan != null, "本机没有非回环 IPv4 地址");
    Path recv = home.resolve("recv");
    var dest = new StorageScp(new StorageScpOptions("DEST", "0.0.0.0", 0, recv, Set.of(), Set.of(), Set.of(),
        null), e -> { }, null);
    dest.start();
    closeables.add(dest::stop);
    new NodeStore(paths).add(new Node("dest", "DEST", lan, dest.port(), false, null, null), false);
    start();
    try (var c = connector()) {
      var r = new RetrieveService().move(c, study(qrNode(), "DEST", null));
      assertThat(r.completed()).as("目标 " + lan + "，状态 " + r.finalStatus()).isEqualTo(3);
    }
  }

  /** 没有匹配的实例时不连接移动目标，直接以 0 个子操作成功结束。 */
  @Test
  void moveMatchingNothingDoesNotContactDestination() throws Exception {
    var accepted = new java.util.concurrent.atomic.AtomicInteger();
    try (var listener = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
      Thread.ofVirtual().start(() -> {
        while (true) {
          try (var s = listener.accept()) {
            accepted.incrementAndGet();
          } catch (IOException e) {
            return;
          }
        }
      });
      new NodeStore(paths).add(new Node("dest", "DEST", "127.0.0.1", listener.getLocalPort(), false, null, null),
          false);
      start();
      try (var c = connector()) {
        var r = new RetrieveService().move(c, new RetrieveRequest(qrNode(), Level.STUDY,
            Map.of(TagPath.parse("StudyInstanceUID"), "9.9.9"), "DEST", null, null, List.of()));
        assertThat(r.finalStatus().hex()).isEqualTo("0x0000");
        assertThat(r.completed()).isZero();
        assertThat(r.failed()).isZero();
      }
    }
    assertThat(accepted).hasValue(0);
    awaitEvent("qr_retrieve");
    assertThat(events).anySatisfy(e -> {
      assertThat(e.event()).isEqualTo("qr_retrieve");
      assertThat(e.data()).containsEntry("op", "C-MOVE").containsEntry("instances", 0)
          .containsEntry("completed", 0).containsEntry("failed", 0);
    });
  }

  @Test
  void moveUnknownDestinationReturnsA801() {
    start();
    try (var c = connector()) {
      var r = new RetrieveService().move(c, study(qrNode(), "NOPE", null));
      assertThat(r.finalStatus().hex()).isEqualTo("0xA801");
    }
  }

  @Test
  void moveToProductionNodeRefused() {
    new NodeStore(paths).add(new Node("prod", "PRODPACS", "127.0.0.1", 104, true, null, null), false);
    start();
    try (var c = connector()) {
      var r = new RetrieveService().move(c, study(qrNode(), "PRODPACS", null));
      assertThat(r.finalStatus().hex()).isEqualTo("0xA801");
    }
  }

  @Test
  void getOnSameAssociation() throws Exception {
    start();
    Path out = home.resolve("out");
    try (var c = connector()) {
      var r = new RetrieveService().get(c, study(qrNode(), null, out), e -> { });
      assertThat(r.error()).isNull();
      assertThat(r.completed()).isEqualTo(3);
    }
    assertThat(count(out)).isEqualTo(3);
  }

  @Test
  void getUnnegotiatedSopClassFailsOnlyThatSubOperation() throws Exception {
    TestDicom.ct().patient("ZHANG^SAN", "P1").study(STUDY).series(SERIES).sop(SERIES + ".9")
        .set(Tag.SOPClassUID, VR.UI, PRIVATE_SOP_CLASS).write(dir.resolve("0private.dcm")); // 排在最前，后续实例不应受影响
    start();
    try (var c = connector()) {
      var r = new RetrieveService().get(c, study(qrNode(), null, home.resolve("out")), e -> { });
      assertThat(r.completed()).isEqualTo(3);
      assertThat(r.failed()).isEqualTo(1);
      assertThat(r.failedSopInstanceUids()).containsExactly(SERIES + ".9");
    }
  }

  /** 索引后文件被改写成另一种传输语法：按发送时文件实际的传输语法选择表示上下文，而不是索引中记录的。 */
  @Test
  void getUsesTransferSyntaxOfTheFileAtSendTime() throws Exception {
    var jpegThenNative = TestDicom.ct().patient("ZHANG^SAN", "P1").study(STUDY).series(SERIES).sop(SERIES + ".4");
    TestDicom.writeEncapsulated(dir.resolve("4.dcm"), jpegThenNative.attributes(),
        org.dcm4che3.data.UID.JPEGBaseline8Bit, new byte[] {1, 2, 3, 4});
    start();
    // 索引中 4 是 JPEG、2 是显式小端；之后 4 改写为显式小端，2 改写为 JPEG（对方只接受了显式小端）
    jpegThenNative.write(dir.resolve("4.dcm"));
    TestDicom.writeEncapsulated(dir.resolve("2.dcm"), TestDicom.read(dir.resolve("2.dcm")),
        org.dcm4che3.data.UID.JPEGBaseline8Bit, new byte[] {1, 2, 3, 4});

    Path out = home.resolve("out");
    try (var c = connector()) {
      var r = new RetrieveService().get(c, study(qrNode(), null, out), e -> { });
      assertThat(r.completed()).isEqualTo(3);
      assertThat(r.failed()).isEqualTo(1);
      assertThat(r.failedSopInstanceUids()).containsExactly(SERIES + ".2");
    }
  }

  @Test
  void missingFileCountsAsFailedSubOperation() throws Exception {
    start();
    Files.delete(dir.resolve("2.dcm"));
    try (var c = connector()) {
      var r = new RetrieveService().get(c, study(qrNode(), null, home.resolve("out")), e -> { });
      assertThat(r.completed()).isEqualTo(2);
      assertThat(r.failed()).isEqualTo(1);
    }
  }

  @Test
  void storageScpUpdatesIndex() {
    start();
    var recv = new StorageScp(new StorageScpOptions("STORE", "127.0.0.1", 0, dir, Set.of(), Set.of(), Set.of(),
        null), e -> { }, null, index);
    recv.start();
    closeables.add(recv::stop);
    Path extra = TestDicom.ct().patient("WANG^WU", "P2").write(home.resolve("src/new.dcm"));
    var source = io.dcmknife.testing.TestRetrieveScp.start("SRC", List.of(extra),
        Map.of("STORE", new Node(null, "STORE", "127.0.0.1", recv.port(), false, null, null)));
    closeables.add(source::close);
    try (var c = connector()) {
      var moved = new RetrieveService().move(c, new RetrieveRequest(
          new Node(null, "SRC", "127.0.0.1", source.port(), false, null, null), Level.STUDY,
          Map.of(TagPath.parse("StudyInstanceUID"), "1.2.3"), "STORE", null, null, List.of()));
      assertThat(moved.completed()).isEqualTo(1);
      var patients = new FindService().find(c, new FindRequest(qrNode(), Level.PATIENT,
          Map.of(TagPath.parse("PatientID"), "P2"), List.of(), "patient-root", 0));
      assertThat(patients.count()).isEqualTo(1);
    }
  }

  @Test
  void cancelDuringGet() {
    for (int i = 10; i < 40; i++) {
      TestDicom.ct().patient("ZHANG^SAN", "P1").study(STUDY).series(SERIES).sop(SERIES + "." + i)
          .write(dir.resolve(i + ".dcm"));
    }
    start();
    var stop = new StopSignal();
    try (var c = connector()) {
      var r = new RetrieveService(e -> { }, stop).get(c, study(qrNode(), null, home.resolve("out")), e -> {
        if (e.event().equals("file_stored")) {
          stop.stop();
        }
      });
      assertThat(r.finalStatus().hex()).isEqualTo("0xFE00");
      assertThat(r.completed()).isLessThan(33);
    }
  }
}
