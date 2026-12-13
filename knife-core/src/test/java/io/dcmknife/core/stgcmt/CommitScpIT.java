package io.dcmknife.core.stgcmt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import io.dcmknife.testing.TestSender;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommitScpIT {
  @TempDir Path t;
  final List<KnifeEvent> events = new CopyOnWriteArrayList<>();
  final List<AutoCloseable> closeables = new ArrayList<>();
  StorageScp scp;

  StorageScp start(CommitOptions commit) {
    var opts = new StorageScpOptions("STORESCP", "127.0.0.1", TestScp.freePort(), t.resolve("recv"), Set.of(),
        Set.of(), Set.of(), null, commit);
    scp = new StorageScp(opts, events::add, new DiagnosisStore(AppPaths.resolve(t.resolve("home"), null)));
    scp.start();
    return scp;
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
  void summaryCountsCommitRequests() throws Exception {
    start(CommitOptions.DEFAULT);
    List<CommitItem> items = sendImages(1);
    scu("MODALITY").request(scp.port(), "STORESCP", TestDicom.newUid(), items, 5_000);
    awaitEvent("commit_report", 1);

    assertThat(scp.summary().commitRequests()).isEqualTo(1);
    assertThat(scp.summary().commitReportsFailed()).isZero();
  }
}
