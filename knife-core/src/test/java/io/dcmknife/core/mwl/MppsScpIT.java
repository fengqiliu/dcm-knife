package io.dcmknife.core.mwl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MppsScpIT {
  @TempDir Path t;
  final List<KnifeEvent> events = new CopyOnWriteArrayList<>();
  MwlScp scp;
  Path data;

  MwlScp start(boolean mpps) {
    data = t.resolve("mwl/worklist.json");
    if (!Files.exists(data)) {
      WorklistSource.writeSample(data);
    }
    scp = new MwlScp(new MwlScpOptions("MWLSCP", "127.0.0.1", 0, data, Set.of(), mpps, t.resolve("data/mpps")),
        events::add, null);
    scp.start();
    return scp;
  }

  @AfterEach
  void stop() {
    if (scp != null) {
      scp.stop();
    }
  }

  /** 工作列表中该 Accession 的 Study Instance UID，没有时新建一个。 */
  String studyOf(String accession) {
    return new WorklistSource(data).entries().stream()
        .filter(e -> accession.equals(e.getString(Tag.AccessionNumber)))
        .map(e -> e.getString(Tag.StudyInstanceUID)).findFirst().orElseGet(TestDicom::newUid);
  }

  Attributes create(String accession) {
    Attributes a = new Attributes();
    a.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    a.setString(Tag.PatientName, VR.PN, "张三");
    a.setString(Tag.PatientID, VR.LO, "P0001");
    a.setString(Tag.PerformedProcedureStepID, VR.SH, "PPS1");
    a.setString(Tag.PerformedStationAETitle, VR.AE, "CT01");
    a.setString(Tag.PerformedProcedureStepStartDate, VR.DA, "20261213");
    a.setString(Tag.PerformedProcedureStepStartTime, VR.TM, "090000");
    a.setString(Tag.PerformedProcedureStepStatus, VR.CS, "IN PROGRESS");
    a.setString(Tag.Modality, VR.CS, "CT");
    Sequence sps = a.newSequence(Tag.ScheduledStepAttributesSequence, 1);
    Attributes item = new Attributes();
    item.setString(Tag.AccessionNumber, VR.SH, accession);
    item.setString(Tag.StudyInstanceUID, VR.UI, studyOf(accession));
    sps.add(item);
    return a;
  }

  static Attributes complete() {
    Attributes a = new Attributes();
    a.setString(Tag.PerformedProcedureStepStatus, VR.CS, "COMPLETED");
    a.setString(Tag.PerformedProcedureStepEndDate, VR.DA, "20261213");
    a.setString(Tag.PerformedProcedureStepEndTime, VR.TM, "093000");
    Attributes s = new Attributes();
    s.setString(Tag.SeriesInstanceUID, VR.UI, TestDicom.newUid());
    a.newSequence(Tag.PerformedSeriesSequence, 1).add(s);
    return a;
  }

  List<KnifeEvent> mpps() {
    return events.stream().filter(e -> e.event().equals("mpps_received")).toList();
  }

  @Test
  @SuppressWarnings("unchecked")
  void createThenCompleteIsRecordedAndMatched() throws Exception {
    start(true);
    String iuid = TestDicom.newUid();
    try (var scu = new TestMppsScu(scp.port(), "MWLSCP")) {
      assertThat(scu.create(iuid, create("ACC0001")).status()).isZero();
      assertThat(scu.set(iuid, complete()).status()).isZero();
    }

    assertThat(mpps()).hasSize(2);
    Map<String, Object> created = mpps().get(0).data();
    assertThat(created).containsEntry("op", "create").containsEntry("sopInstanceUid", iuid)
        .containsEntry("status", "IN PROGRESS").containsEntry("callingAet", "CT01")
        .containsEntry("responseStatus", "0x0000");
    assertThat((Map<String, Object>) created.get("worklistMatch")).containsEntry("matched", true)
        .containsEntry("by", "accessionNumber").containsEntry("accessionNumber", "ACC0001")
        .containsEntry("patientId", "P0001");
    Map<String, Object> set = mpps().get(1).data();
    assertThat(set).containsEntry("op", "set").containsEntry("status", "COMPLETED");
    assertThat((List<?>) set.get("findings")).isEmpty();
    assertThat(t.resolve("data/mpps/" + iuid + ".dcm")).isRegularFile();
    assertThat(scp.summary().mppsCreated()).isEqualTo(1);
    assertThat(scp.summary().mppsSet()).isEqualTo(1);
    assertThat(scp.summary().mppsRejected()).isZero();
    assertThat(events.getFirst().data()).containsEntry("mpps", true)
        .containsEntry("mppsDir", t.resolve("data/mpps").toString());
  }

  @Test
  void setAfterCompletedIsRefused() throws Exception {
    start(true);
    String iuid = TestDicom.newUid();
    try (var scu = new TestMppsScu(scp.port(), "MWLSCP")) {
      scu.create(iuid, create("ACC0001"));
      scu.set(iuid, complete());

      var rsp = scu.set(iuid, complete());

      assertThat(rsp.status()).isEqualTo(0x0110);
      assertThat(rsp.command().getInt(Tag.ErrorID, 0)).isEqualTo(0xA310);
    }
    assertThat(mpps().getLast().data()).containsEntry("responseStatus", "0x0110").containsKey("messageZh");
    assertThat(scp.summary().mppsRejected()).isEqualTo(1);
  }

  @Test
  void duplicateCreateIsRefused() throws Exception {
    start(true);
    String iuid = TestDicom.newUid();
    try (var scu = new TestMppsScu(scp.port(), "MWLSCP")) {
      scu.create(iuid, create("ACC0001"));
      assertThat(scu.create(iuid, create("ACC0001")).status()).isEqualTo(0x0111);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void findingsAreReportedButCreateAccepted() throws Exception {
    start(true);
    Attributes a = create("NOPE");
    a.remove(Tag.Modality);
    try (var scu = new TestMppsScu(scp.port(), "MWLSCP")) {
      assertThat(scu.create(TestDicom.newUid(), a).status()).isZero();
    }

    var findings = (List<Map<String, Object>>) mpps().getFirst().data().get("findings");
    assertThat(findings).anySatisfy(f -> assertThat(f).containsEntry("level", "error")
        .containsEntry("code", "MISSING_MODALITY"));
    assertThat(findings).anySatisfy(f -> assertThat(f).containsEntry("code", "UNSCHEDULED"));
  }

  @Test
  void setAfterRestartFindsEarlierCreate() throws Exception {
    start(true);
    String iuid = TestDicom.newUid();
    try (var scu = new TestMppsScu(scp.port(), "MWLSCP")) {
      scu.create(iuid, create("ACC0001"));
    }
    scp.stop();
    start(true);

    try (var scu = new TestMppsScu(scp.port(), "MWLSCP")) {
      assertThat(scu.set(iuid, complete()).status()).isZero();
    }
  }

  @Test
  void noMppsRejectsPresentationContext() {
    start(false);

    assertThatThrownBy(() -> {
      try (var scu = new TestMppsScu(scp.port(), "MWLSCP")) {
        scu.create(TestDicom.newUid(), create("ACC0001"));
      }
    });
    assertThat(events.getFirst().data()).doesNotContainKey("mpps");
    assertThat(Files.exists(t.resolve("data/mpps"))).isFalse();
  }
}
