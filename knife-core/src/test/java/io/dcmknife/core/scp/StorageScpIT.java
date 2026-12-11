package io.dcmknife.core.scp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.AssociationReport.Outcome;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import io.dcmknife.testing.TestSender;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StorageScpIT {
  @TempDir Path t;
  private final List<KnifeEvent> events = new CopyOnWriteArrayList<>();
  private StorageScp scp;

  private StorageScp scp(Set<String> acceptCalling, Integer respondStatus, int port) {
    var opts = new StorageScpOptions("STORESCP", "127.0.0.1", port, t.resolve("recv"), acceptCalling,
        Set.of(), Set.of(), respondStatus);
    scp = new StorageScp(opts, events::add, new DiagnosisStore(AppPaths.resolve(t.resolve("home"), null)));
    return scp;
  }

  private StorageScp started() {
    var s = scp(Set.of(), null, TestScp.freePort());
    s.start();
    return s;
  }

  @AfterEach
  void stop() {
    if (scp != null) {
      scp.stop(); // 会等正在进行的关联收尾，避免报告写到已删除的临时目录
    }
  }

  private List<KnifeEvent> eventsNamed(String name) {
    return events.stream().filter(e -> e.event().equals(name)).toList();
  }

  private void awaitEvent(String name, int count) throws InterruptedException {
    for (int i = 0; i < 200 && eventsNamed(name).size() < count; i++) {
      Thread.sleep(25);
    }
  }

  @Test
  void storesIntoPatientStudySeriesLayout() throws Exception {
    var s = started();
    Attributes ds = TestDicom.ct().charset("ISO_IR 192").patient("张三", "P/1").attributes();
    Path f = TestDicom.writeAttributes(t.resolve("a.dcm"), ds);
    assertThat(TestSender.send(s.port(), "STORESCP", "MODALITY", f)).isZero();
    Path expected = t.resolve("recv/P_1/" + ds.getString(Tag.StudyInstanceUID) + "/"
        + ds.getString(Tag.SeriesInstanceUID) + "/" + ds.getString(Tag.SOPInstanceUID) + ".dcm");
    assertThat(expected).exists();
    assertThat(TestDicom.read(expected).getString(Tag.PatientName)).isEqualTo("张三");
    assertThat(eventsNamed("scp_started")).singleElement()
        .satisfies(e -> assertThat(e.data()).containsEntry("port", s.port()).containsEntry("aet", "STORESCP"));
    assertThat(eventsNamed("file_stored")).singleElement().satisfies(e -> assertThat(e.data())
        .containsEntry("path", expected.toString())
        .containsEntry("callingAet", "MODALITY")
        .containsEntry("patientId", "P/1")
        .containsEntry("duplicate", false)
        .containsEntry("sopInstanceUid", ds.getString(Tag.SOPInstanceUID)));
    awaitEvent("association", 1);
    var report = (AssociationReport) eventsNamed("association").get(0).data().get("report");
    assertThat(report.outcome()).isEqualTo(Outcome.ESTABLISHED);
    assertThat(report.remote().aet()).isEqualTo("MODALITY");
    assertThat(s.summary().filesStored()).isEqualTo(1);
    assertThat(s.summary().associations()).isEqualTo(1);
  }

  @Test
  void respondStatusA700DoesNotStore() throws Exception {
    var s = scp(Set.of(), 0xA700, TestScp.freePort());
    s.start();
    Path f = TestDicom.ct().write(t.resolve("a.dcm"));
    assertThat(TestSender.send(s.port(), "STORESCP", "MODALITY", f)).isEqualTo(0xA700);
    assertThat(t.resolve("recv")).satisfiesAnyOf(
        p -> assertThat(p).doesNotExist(), p -> assertThat(p).isEmptyDirectory());
    assertThat(eventsNamed("store_failed")).singleElement()
        .satisfies(e -> assertThat(e.data()).containsEntry("status", "0xA700"));
    assertThat(s.summary().failures()).isEqualTo(1);
  }

  @Test
  void calledAeMismatchRejected() throws Exception {
    var s = started();
    Path f = TestDicom.ct().write(t.resolve("a.dcm"));
    assertThatThrownBy(() -> TestSender.send(s.port(), "OTHER", "MODALITY", f));
    awaitEvent("association", 1);
    var report = (AssociationReport) eventsNamed("association").get(0).data().get("report");
    assertThat(report.outcome()).isEqualTo(Outcome.REJECTED);
    assertThat(report.error().code()).isEqualTo("ASSOC_REJECTED_CALLED_AE");
  }

  @Test
  void callingAeNotInAllowListRejected() throws Exception {
    var s = scp(Set.of("RIS"), null, TestScp.freePort());
    s.start();
    Path f = TestDicom.ct().write(t.resolve("a.dcm"));
    assertThatThrownBy(() -> TestSender.send(s.port(), "STORESCP", "MODALITY", f));
    awaitEvent("association", 1);
    var report = (AssociationReport) eventsNamed("association").get(0).data().get("report");
    assertThat(report.error().code()).isEqualTo("ASSOC_REJECTED_CALLING_AE");
    assertThat(TestSender.send(s.port(), "STORESCP", "RIS", f)).isZero();
  }

  @Test
  void portInUse() throws Exception {
    try (var socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
      assertThatThrownBy(() -> scp(Set.of(), null, socket.getLocalPort()).start())
          .extracting("code").isEqualTo(ErrorCode.PORT_IN_USE);
    }
  }

  @Test
  void duplicateFlagged() throws Exception {
    var s = started();
    Path f = TestDicom.ct().write(t.resolve("a.dcm"));
    TestSender.send(s.port(), "STORESCP", "MODALITY", f);
    TestSender.send(s.port(), "STORESCP", "MODALITY", f);
    var stored = eventsNamed("file_stored");
    assertThat(stored).hasSize(2);
    assertThat(stored.get(1).data()).containsEntry("duplicate", true);
  }

  @Test
  void diagnosisReportsSaved() throws Exception {
    var s = started();
    TestSender.send(s.port(), "STORESCP", "MODALITY", TestDicom.ct().write(t.resolve("a.dcm")));
    awaitEvent("association", 1);
    Path dir = AppPaths.resolve(t.resolve("home"), null).diagnosis();
    try (var files = Files.walk(dir)) {
      assertThat(files.filter(p -> p.toString().endsWith(".json"))).hasSize(1);
    }
  }
}
