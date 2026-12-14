package io.dcmknife.core.mpps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.mwl.MwlScp;
import io.dcmknife.core.mwl.MwlScpOptions;
import io.dcmknife.core.mwl.WorklistSource;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Commands;
import org.dcm4che3.net.Dimse;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.AbstractDicomService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(20)
class MppsClientIT {
  @TempDir Path t;
  final List<KnifeEvent> events = new CopyOnWriteArrayList<>();
  MwlScp scp;
  Path data;

  Node start() {
    data = t.resolve("mwl/worklist.json");
    WorklistSource.writeSample(data);
    scp = new MwlScp(new MwlScpOptions("RIS", "127.0.0.1", 0, data, Set.of(), true, t.resolve("mpps")),
        events::add, null);
    scp.start();
    return new Node(null, "RIS", "127.0.0.1", scp.port(), false, null, null);
  }

  @AfterEach
  void stop() {
    if (scp != null) scp.stop();
  }

  String studyOf(String accession) {
    return new WorklistSource(data).entries().stream()
        .filter(e -> accession.equals(e.getString(Tag.AccessionNumber)))
        .map(e -> e.getString(Tag.StudyInstanceUID)).findFirst().orElseThrow();
  }

  /** 按工作列表中 ACC0001 生成的一个 CT 序列（2 幅）和一个剂量报告。 */
  List<Path> exam() {
    String study = studyOf("ACC0001");
    String series = TestDicom.newUid();
    TestDicom.ct().charset("ISO_IR 192").patient("张三", "P0001").study(study).series(series)
        .set(Tag.AccessionNumber, VR.SH, "ACC0001").write(t.resolve("exam/1.dcm"));
    TestDicom.ct().charset("ISO_IR 192").patient("张三", "P0001").study(study).series(series)
        .set(Tag.AccessionNumber, VR.SH, "ACC0001").write(t.resolve("exam/2.dcm"));
    Attributes sr = new Attributes();
    sr.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    sr.setString(Tag.SOPClassUID, VR.UI, UID.XRayRadiationDoseSRStorage);
    sr.setString(Tag.SOPInstanceUID, VR.UI, TestDicom.newUid());
    sr.setString(Tag.StudyInstanceUID, VR.UI, study);
    sr.setString(Tag.SeriesInstanceUID, VR.UI, TestDicom.newUid());
    sr.setString(Tag.Modality, VR.CS, "SR");
    sr.setString(Tag.PatientName, VR.PN, "张三");
    sr.setString(Tag.PatientID, VR.LO, "P0001");
    sr.setString(Tag.AccessionNumber, VR.SH, "ACC0001");
    TestDicom.writeAttributes(t.resolve("exam/dose.dcm"), sr);
    return List.of(t.resolve("exam"));
  }

  MppsClient.Response send(Node node, List<Path> inputs, String status) {
    try (var connector = new ScuConnector("CT01", Timeouts.defaults(), false, null)) {
      return MppsClient.report(connector, node, inputs, status, StopSignal.NEVER);
    }
  }

  @SuppressWarnings("unchecked")
  List<Map<String, Object>> received() {
    return events.stream().filter(e -> e.event().equals("mpps_received")).map(KnifeEvent::data).toList();
  }

  @Test
  @SuppressWarnings("unchecked")
  void completedExamIsAcceptedAndMatchesWorklist() {
    Node node = start();
    var response = send(node, exam(), MppsClient.COMPLETED);

    assertThat(response.diagnosis().error()).isNull();
    var r = response.result();
    assertThat(r.instances()).isEqualTo(3);
    assertThat(r.series()).isEqualTo(2);
    assertThat(r.accessionNumber()).isEqualTo("ACC0001");
    assertThat(r.requestedStatus()).isEqualTo("COMPLETED");
    assertThat(r.performedProcedureStepId()).hasSizeLessThanOrEqualTo(16);
    assertThat(r.create().hex()).isEqualTo("0x0000");
    assertThat(r.set().hex()).isEqualTo("0x0000");

    assertThat(received()).hasSize(2);
    var created = received().get(0);
    assertThat(created).containsEntry("op", "create").containsEntry("callingAet", "CT01")
        .containsEntry("sopInstanceUid", r.sopInstanceUid());
    assertThat((Map<String, Object>) created.get("worklistMatch")).containsEntry("matched", true);
    assertThat((List<?>) created.get("findings")).isEmpty();
    assertThat((List<?>) received().get(1).get("findings")).isEmpty();

    Attributes stored = TestDicom.read(t.resolve("mpps/" + r.sopInstanceUid() + ".dcm"));
    assertThat(stored.getString(Tag.PatientName)).isEqualTo("张三");
    assertThat(stored.getString(Tag.Modality)).isEqualTo("CT");
    Sequence series = stored.getSequence(Tag.PerformedSeriesSequence);
    assertThat(series).hasSize(2);
    int images = series.stream().mapToInt(s -> s.getSequence(Tag.ReferencedImageSequence).size()).sum();
    int other = series.stream()
        .mapToInt(s -> s.getSequence(Tag.ReferencedNonImageCompositeSOPInstanceSequence).size()).sum();
    assertThat(images).isEqualTo(2);
    assertThat(other).isEqualTo(1);
  }

  @Test
  void discontinuedAndInProgress() {
    Node node = start();
    List<Path> inputs = exam();
    var stopped = send(node, inputs, MppsClient.DISCONTINUED);
    assertThat(stopped.diagnosis().error()).isNull();
    assertThat(TestDicom.read(t.resolve("mpps/" + stopped.result().sopInstanceUid() + ".dcm"))
        .getString(Tag.PerformedProcedureStepStatus)).isEqualTo("DISCONTINUED");

    var open = send(node, inputs, MppsClient.IN_PROGRESS);
    assertThat(open.diagnosis().error()).isNull();
    assertThat(open.result().set()).isNull();
    assertThat(open.result().sopInstanceUid()).isNotEqualTo(stopped.result().sopInstanceUid());
    assertThat(received()).hasSize(3);
  }

  @Test
  void rejectedCreateSkipsSet() throws Exception {
    var peer = new AbstractDicomService(UID.ModalityPerformedProcedureStep) {
      int calls;

      @Override
      protected void onDimseRQ(Association as, PresentationContext pc, Dimse dimse, Attributes cmd,
          Attributes data) throws IOException {
        calls++;
        Attributes rsp = Commands.mkNCreateRSP(cmd, Status.ProcessingFailure);
        rsp.setString(Tag.ErrorComment, VR.LO, "unknown accession");
        as.writeDimseRSP(pc, rsp);
      }
    };
    data = t.resolve("mwl/worklist.json");
    WorklistSource.writeSample(data);
    try (var ris = TestScp.start("RIS").withService(peer)) {
      var node = new Node(null, "RIS", "127.0.0.1", ris.port(), false, null, null);
      var response = send(node, exam(), MppsClient.COMPLETED);
      assertThat(response.diagnosis().error().code()).isEqualTo("DIMSE_FAILURE");
      assertThat(response.diagnosis().error().message()).contains("N-CREATE", "unknown accession");
      assertThat(response.result().create().hex()).isEqualTo("0x0110");
      assertThat(response.result().set()).isNull();
      assertThat(peer.calls).isOne();
    }
  }

  @Test
  void inputsMustDescribeOneExam() {
    TestDicom.ct().write(t.resolve("a.dcm"));
    TestDicom.ct().write(t.resolve("b.dcm"));
    var node = new Node(null, "RIS", "127.0.0.1", TestScp.freePort(), false, null, null);
    assertThatThrownBy(() -> send(node, List.of(t.resolve("a.dcm"), t.resolve("b.dcm")), MppsClient.COMPLETED))
        .isInstanceOf(KnifeException.class).hasMessageContaining("Study Instance UID");
    TestDicom.writeDicomdir(t.resolve("only/DICOMDIR"));
    assertThatThrownBy(() -> send(node, List.of(t.resolve("only")), MppsClient.COMPLETED))
        .isInstanceOf(KnifeException.class).hasMessageContaining("没有");
  }
}
