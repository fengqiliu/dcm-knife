package io.dcmknife.core.stgcmt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.scp.ScpExitCondition;
import io.dcmknife.core.scp.ScpRunner;
import io.dcmknife.core.scp.ScpSummary;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import io.dcmknife.testing.TestSender;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.ApplicationEntity;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.service.DicomServiceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommitScpIT {
  @TempDir Path t;
  final List<KnifeEvent> events = new CopyOnWriteArrayList<>();
  final List<AutoCloseable> closeables = new ArrayList<>();
  StorageScp scp;

  AppPaths paths() {
    return AppPaths.resolve(t.resolve("home"), null);
  }

  StorageScp create(CommitOptions commit) {
    return create(commit, CommitService.Timing.DEFAULT);
  }

  StorageScp create(CommitOptions commit, CommitService.Timing timing) {
    var opts = new StorageScpOptions("STORESCP", "127.0.0.1", TestScp.freePort(), t.resolve("recv"), Set.of(),
        Set.of(), Set.of(), null, commit);
    scp = new StorageScp(opts, events::add, new DiagnosisStore(paths()), null, new NodeStore(paths()), timing);
    return scp;
  }

  StorageScp start(CommitOptions commit) {
    create(commit).start();
    return scp;
  }

  static CommitOptions commit(CommitOptions.ReplyMode mode, String replyTo, Integer replyPort, Duration delay) {
    return new CommitOptions(true, mode, replyTo, replyPort, CommitFaults.NONE, delay);
  }

  @AfterEach
  void stop() throws Exception {
    if (scp != null) {
      scp.stop();
    }
    for (AutoCloseable c : closeables) {
      c.close();
    }
  }

  TestCommitScu scu(String aet) {
    var scu = new TestCommitScu(aet);
    closeables.add(scu);
    return scu;
  }

  List<CommitItem> sendImages(int n) throws Exception {
    List<CommitItem> items = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      Attributes ds = TestDicom.ct().attributes();
      Path f = TestDicom.writeAttributes(t.resolve("src/" + i + ".dcm"), ds);
      assertThat(TestSender.send(scp.port(), "STORESCP", "MODALITY", f)).isZero();
      items.add(new CommitItem(UID.CTImageStorage, ds.getString(Tag.SOPInstanceUID)));
    }
    return items;
  }

  List<KnifeEvent> named(String name) {
    return events.stream().filter(e -> e.event().equals(name)).toList();
  }

  void awaitEvent(String name, int count) throws InterruptedException {
    for (int i = 0; i < 400 && named(name).size() < count; i++) {
      Thread.sleep(25);
    }
  }

  @Test
  void sameAssociationReportsSuccess() throws Exception {
    start(CommitOptions.DEFAULT);
    List<CommitItem> items = sendImages(3);
    var scu = scu("MODALITY");
    String tx = TestDicom.newUid();

    assertThat(scu.request(scp.port(), "STORESCP", tx, items, 5_000)).isZero();

    var report = scu.awaitReport(5_000);
    assertThat(report).isNotNull();
    assertThat(report.eventTypeId()).isEqualTo(1);
    assertThat(report.newAssociation()).isFalse();
    assertThat(report.succeeded()).isEqualTo(3);
    assertThat(report.info().getString(Tag.TransactionUID)).isEqualTo(tx);
    awaitEvent("commit_report", 1);
    assertThat(named("commit_request")).singleElement().satisfies(e -> assertThat(e.data())
        .containsEntry("callingAet", "MODALITY").containsEntry("transactionUid", tx).containsEntry("count", 3));
    assertThat(named("commit_report")).singleElement().satisfies(e -> assertThat(e.data())
        .containsEntry("transactionUid", tx).containsEntry("mode", "same").containsEntry("ok", true)
        .containsEntry("succeeded", 3).containsEntry("failed", 0).containsEntry("failuresTruncated", false));
    assertThat(named("scp_started")).singleElement()
        .satisfies(e -> assertThat(e.data()).containsEntry("commit", true));
  }

  @Test
  void partialFailureUsesEventType2() throws Exception {
    start(CommitOptions.DEFAULT);
    List<CommitItem> items = new ArrayList<>(sendImages(2));
    String missing = TestDicom.newUid();
    items.add(new CommitItem(UID.CTImageStorage, missing));
    var scu = scu("MODALITY");

    assertThat(scu.request(scp.port(), "STORESCP", TestDicom.newUid(), items, 5_000)).isZero();

    var report = scu.awaitReport(5_000);
    assertThat(report.eventTypeId()).isEqualTo(2);
    assertThat(report.succeeded()).isEqualTo(2);
    Attributes failed = report.info().getNestedDataset(Tag.FailedSOPSequence);
    assertThat(failed.getString(Tag.ReferencedSOPInstanceUID)).isEqualTo(missing);
    assertThat(failed.getInt(Tag.FailureReason, 0)).isEqualTo(0x0112);
    awaitEvent("commit_report", 1);
    @SuppressWarnings("unchecked")
    var failures = (List<Map<String, Object>>) named("commit_report").getFirst().data().get("failures");
    assertThat(failures).singleElement().satisfies(f -> assertThat(f)
        .containsEntry("sopInstanceUid", missing).containsEntry("reason", "0x0112")
        .containsKey("reasonText"));
  }

  @Test
  void noCommitRejectsPresentationContext() throws Exception {
    start(new CommitOptions(false, CommitOptions.ReplyMode.AUTO, null, null, CommitFaults.NONE, Duration.ZERO));
    var scu = scu("MODALITY");

    assertThatThrownBy(() -> scu.request(scp.port(), "STORESCP", TestDicom.newUid(),
        List.of(new CommitItem(UID.CTImageStorage, "1.2.3")), 0));
    assertThat(named("scp_started")).singleElement()
        .satisfies(e -> assertThat(e.data()).doesNotContainKey("commit"));
  }

  @Test
  void newModeReportsOnSeparateAssociation() throws Exception {
    var scu = scu("MODALITY");
    int listen = scu.listen();
    start(commit(CommitOptions.ReplyMode.NEW, "MODALITY@127.0.0.1:" + listen, null, Duration.ZERO));
    List<CommitItem> items = sendImages(2);

    assertThat(scu.request(scp.port(), "STORESCP", TestDicom.newUid(), items, 0)).isZero();

    var report = scu.awaitReport(10_000);
    assertThat(report).isNotNull();
    assertThat(report.newAssociation()).isTrue();
    assertThat(report.fromAet()).isEqualTo("STORESCP");
    assertThat(report.succeeded()).isEqualTo(2);
    awaitEvent("commit_report", 1);
    assertThat(named("commit_report")).singleElement().satisfies(e -> assertThat(e.data())
        .containsEntry("mode", "new").containsEntry("ok", true)
        .containsEntry("destination", "MODALITY@127.0.0.1:" + listen));
    awaitOutbound();
  }

  void awaitOutbound() throws InterruptedException {
    for (int i = 0; i < 200 && outbound().isEmpty(); i++) {
      Thread.sleep(25);
    }
    assertThat(outbound()).singleElement().satisfies(e -> {
      var report = (AssociationReport) e.data().get("report");
      assertThat(report.direction()).isEqualTo(AssociationReport.Direction.OUTBOUND);
    });
  }

  List<KnifeEvent> outbound() {
    return named("association").stream().filter(e -> Boolean.TRUE.equals(e.data().get("outbound"))).toList();
  }

  @Test
  void autoFallsBackToNewAssociationWhenRequesterClosed() throws Exception {
    var scu = scu("MODALITY");
    int listen = scu.listen();
    start(commit(CommitOptions.ReplyMode.AUTO, null, listen, Duration.ofSeconds(1)));
    List<CommitItem> items = sendImages(1);

    assertThat(scu.request(scp.port(), "STORESCP", TestDicom.newUid(), items, 0)).isZero();

    var report = scu.awaitReport(10_000);
    assertThat(report).isNotNull();
    assertThat(report.newAssociation()).isTrue();
    assertThat(report.eventTypeId()).isEqualTo(1);
    awaitEvent("commit_report", 1);
    assertThat(named("commit_report").getFirst().data()).containsEntry("mode", "new").containsEntry("ok", true);
  }

  @Test
  void replyTargetFromNodesByCallingAet() throws Exception {
    var scu = scu("MODALITY");
    int listen = scu.listen();
    new NodeStore(paths()).add(new Node("ct1", "MODALITY", "127.0.0.1", listen, false, null, null), false);
    start(commit(CommitOptions.ReplyMode.NEW, null, null, Duration.ZERO));

    scu.request(scp.port(), "STORESCP", TestDicom.newUid(), sendImages(1), 0);

    assertThat(scu.awaitReport(10_000)).isNotNull();
    awaitEvent("commit_report", 1);
    assertThat(named("commit_report").getFirst().data()).containsEntry("ok", true)
        .containsEntry("destination", "MODALITY@127.0.0.1:" + listen);
  }

  @Test
  void noReplyTargetGivesChineseDiagnosis() throws Exception {
    start(commit(CommitOptions.ReplyMode.NEW, null, null, Duration.ZERO));

    scu("MODALITY").request(scp.port(), "STORESCP", TestDicom.newUid(), sendImages(1), 0);

    awaitEvent("commit_report", 1);
    assertThat(named("commit_report")).singleElement().satisfies(e -> {
      assertThat(e.data()).containsEntry("ok", false).containsEntry("mode", "new");
      assertThat((String) e.data().get("diagnosis")).contains("--commit-reply-to").containsPattern("\\p{IsHan}");
    });
    assertThat(scp.summary().commitReportsFailed()).isEqualTo(1);
  }

  @Test
  void unreachableReplyTargetGivesDiagnosis() throws Exception {
    start(commit(CommitOptions.ReplyMode.NEW, "MODALITY@127.0.0.1:" + TestScp.freePort(), null, Duration.ZERO));

    scu("MODALITY").request(scp.port(), "STORESCP", TestDicom.newUid(), sendImages(1), 0);

    awaitEvent("commit_report", 1);
    assertThat(named("commit_report")).singleElement().satisfies(e -> {
      assertThat(e.data()).containsEntry("ok", false);
      assertThat((String) e.data().get("diagnosis")).containsPattern("\\p{IsHan}");
    });
  }

  @Test
  void outboundAssociationNotCounted() throws Exception {
    var scu = scu("MODALITY");
    int listen = scu.listen();
    var cond = new ScpExitCondition(null, 2, null, Duration.ofSeconds(4));
    var runner = new ScpRunner();
    var sink = ScpRunner.counting(cond, events::add);
    // 事件经过 counting 包装，出站关联的事件也会到达退出条件
    var opts = new StorageScpOptions("STORESCP", "127.0.0.1", TestScp.freePort(), t.resolve("recv"), Set.of(),
        Set.of(), Set.of(), null, commit(CommitOptions.ReplyMode.NEW, "MODALITY@127.0.0.1:" + listen, null,
        Duration.ZERO));
    scp = new StorageScp(opts, sink, new DiagnosisStore(paths()), null, new NodeStore(paths()));
    StorageScp s = scp;
    CompletableFuture<ScpSummary> run = CompletableFuture.supplyAsync(
        () -> runner.runUntil(List.of(s), cond, sink, List.of()));
    for (int i = 0; i < 200 && s.port() == 0; i++) {
      Thread.sleep(25);
    }
    Thread.sleep(200);

    scu.request(s.port(), "STORESCP", TestDicom.newUid(), List.of(new CommitItem(UID.CTImageStorage, "1.2.3")), 0);
    assertThat(scu.awaitReport(10_000)).isNotNull();

    ScpSummary summary = run.get(15, TimeUnit.SECONDS);
    assertThat(summary.exitReason()).isEqualTo(ScpExitCondition.DURATION);
    assertThat(summary.associations()).isEqualTo(1);
    assertThat(summary.commitRequests()).isEqualTo(1);
    scp = null;
  }

  @Test
  void stopWaitsForPendingReport() throws Exception {
    var scu = scu("MODALITY");
    int listen = scu.listen();
    start(commit(CommitOptions.ReplyMode.NEW, "MODALITY@127.0.0.1:" + listen, null, Duration.ofSeconds(2)));
    List<CommitItem> items = sendImages(1);
    scu.request(scp.port(), "STORESCP", TestDicom.newUid(), items, 0);
    awaitEvent("commit_request", 1);

    long t0 = System.nanoTime();
    scp.stop();
    scp = null;

    assertThat(scu.awaitReport(1_000)).isNotNull();
    assertThat((System.nanoTime() - t0) / 1_000_000).isGreaterThanOrEqualTo(1_500);
    assertThat(named("commit_report")).singleElement()
        .satisfies(e -> assertThat(e.data()).containsEntry("ok", true));
  }

  @Test
  void stopWaitsForPendingReportThenRecordsFailure() throws Exception {
    // 只接受 TCP、从不回应关联请求的目标：回报卡在建立关联上，停止时到限即记为失败
    try (var blackhole = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
      create(commit(CommitOptions.ReplyMode.NEW, "MODALITY@127.0.0.1:" + blackhole.getLocalPort(), null,
          Duration.ofSeconds(1)), new CommitService.Timing(Duration.ofMillis(500), Duration.ofSeconds(30))).start();
      scu("MODALITY").request(scp.port(), "STORESCP", TestDicom.newUid(), sendImages(1), 0);
      awaitEvent("commit_request", 1);

      long t0 = System.nanoTime();
      scp.stop();
      long ms = (System.nanoTime() - t0) / 1_000_000;
      scp = null;

      assertThat(ms).isLessThan(1_000 + 500 + 3_000 + 1_000);
      assertThat(named("commit_report")).singleElement().satisfies(e -> {
        assertThat(e.data()).containsEntry("ok", false);
        assertThat((String) e.data().get("diagnosis")).contains("服务停止前未能发出回报");
      });
      // stop 返回时，被放弃的回报关联已按停止中止并保存诊断报告；之后不再在后台写任何报告
      List<String> outbound = outboundDiagnoses();
      assertThat(outbound).singleElement().asString().contains("按要求停止");
      long before = diagnosisFiles();
      blackhole.close();
      Thread.sleep(1_000);
      assertThat(diagnosisFiles()).as("stop 返回后不再写诊断报告").isEqualTo(before);
    }
  }

  List<String> outboundDiagnoses() throws java.io.IOException {
    Path dir = t.resolve("home").resolve("logs").resolve("diagnosis");
    if (!java.nio.file.Files.isDirectory(dir)) {
      return List.of();
    }
    try (var files = java.nio.file.Files.walk(dir)) {
      return files.filter(java.nio.file.Files::isRegularFile).map(f -> {
        try {
          return java.nio.file.Files.readString(f);
        } catch (java.io.IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      }).filter(text -> text.contains("\"OUTBOUND\"")).toList();
    }
  }

  long diagnosisFiles() throws java.io.IOException {
    Path dir = t.resolve("home").resolve("logs").resolve("diagnosis");
    if (!java.nio.file.Files.isDirectory(dir)) {
      return 0;
    }
    try (var files = java.nio.file.Files.walk(dir)) {
      return files.filter(java.nio.file.Files::isRegularFile).count();
    }
  }

  /** 设备在原关联上不应答 N-EVENT-REPORT：到时限记失败；auto 下也不再新开关联重发（设备可能已经收到）。 */
  @Test
  void sameAssociationReportTimesOut() throws Exception {
    var scu = scu("MODALITY").ignoreReports();
    int listen = scu.listen();
    create(commit(CommitOptions.ReplyMode.AUTO, null, listen, Duration.ZERO),
        new CommitService.Timing(Duration.ofSeconds(15), Duration.ofSeconds(1))).start();
    List<CommitItem> items = sendImages(1);

    var request = CompletableFuture.supplyAsync(() -> {
      try {
        return scu.request(scp.port(), "STORESCP", TestDicom.newUid(), items, 6_000);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    });
    long t0 = System.nanoTime();
    awaitEvent("commit_report", 1);
    long ms = (System.nanoTime() - t0) / 1_000_000;

    assertThat(named("commit_report")).singleElement().satisfies(e -> {
      assertThat(e.data()).containsEntry("ok", false).containsEntry("mode", "same");
      assertThat((String) e.data().get("diagnosis")).contains("设备没有应答 N-EVENT-REPORT（1 秒）");
    });
    assertThat(ms).as("按时限结束，而不是等设备断开").isLessThan(4_000);
    assertThat(request.get(15, TimeUnit.SECONDS)).isZero();
    var first = scu.awaitReport(1_000);
    assertThat(first).isNotNull();
    assertThat(first.newAssociation()).isFalse();
    assertThat(scu.awaitReport(1_000)).as("不在新关联上重发").isNull();
    assertThat(scp.summary().commitReportsFailed()).isEqualTo(1);
  }

  /** 不经 StorageScp，直接在一个测试 Device 上提供 CommitService；返回端口。 */
  int host(CommitService service) throws Exception {
    var device = new Device("commit-host");
    var conn = new Connection();
    conn.setHostname("127.0.0.1");
    conn.setPort(TestScp.freePort());
    var ae = new ApplicationEntity("STORESCP");
    ae.setAssociationAcceptor(true);
    ae.addTransferCapability(new TransferCapability(null, UID.StorageCommitmentPushModel,
        TransferCapability.Role.SCP, UID.ImplicitVRLittleEndian));
    device.addConnection(conn);
    device.addApplicationEntity(ae);
    ae.addConnection(conn);
    var registry = new DicomServiceRegistry();
    registry.addDicomService(service);
    device.setDimseRQHandler(registry);
    ExecutorService executor = Executors.newCachedThreadPool();
    ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    device.setExecutor(executor);
    device.setScheduledExecutor(timer);
    device.bindConnections();
    closeables.add(() -> {
      device.unbindConnections();
      executor.shutdownNow();
      timer.shutdownNow();
    });
    return conn.getPort();
  }

  /** auto：检查时原关联还在，发送前设备断开（发送失败、未发出）——改为新开关联回报。 */
  @Test
  void autoFallsBackWhenRequesterLeavesJustBeforeSameReport() throws Exception {
    var scu = scu("MODALITY");
    int listen = scu.listen();
    var service = new CommitService(commit(CommitOptions.ReplyMode.AUTO, null, listen, Duration.ZERO),
        new CommitLookup.Memory(), events::add, new ReplyTargets(null, listen, null), "STORESCP", null, null,
        CommitService.Timing.DEFAULT, as -> {
          scu.releaseNow();
          try {
            as.waitForSocketClose();
          } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException(e);
          }
        });
    int port = host(service);

    assertThat(scu.request(port, "STORESCP", TestDicom.newUid(),
        List.of(new CommitItem(UID.CTImageStorage, "1.2.3")), 10_000)).isZero();

    awaitEvent("commit_report", 1);
    assertThat(named("commit_report")).singleElement().satisfies(e -> assertThat(e.data())
        .containsEntry("mode", "new").containsEntry("ok", true));
    var report = scu.awaitReport(5_000);
    assertThat(report).isNotNull();
    assertThat(report.newAssociation()).isTrue();
  }

  @Test
  void summaryCountsCommitRequests() throws Exception {
    start(CommitOptions.DEFAULT);
    List<CommitItem> items = sendImages(1);
    scu("MODALITY").request(scp.port(), "STORESCP", TestDicom.newUid(), items, 5_000);
    awaitEvent("commit_report", 1);

    assertThat(scp.summary().commitRequests()).isEqualTo(1);
    assertThat(scp.summary().commitReportsFailed()).isZero();
  }
}
