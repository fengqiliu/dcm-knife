package io.dcmknife.core.mpps;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;

class WorklistLinkTest {

  static Attributes entry(String accession, String patientId, String patientName, String studyUid, String spsId) {
    Attributes a = new Attributes();
    a.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    a.setString(Tag.AccessionNumber, VR.SH, accession);
    a.setString(Tag.PatientID, VR.LO, patientId);
    a.setString(Tag.PatientName, VR.PN, patientName);
    a.setString(Tag.StudyInstanceUID, VR.UI, studyUid);
    Attributes sps = new Attributes();
    sps.setString(Tag.ScheduledProcedureStepID, VR.SH, spsId);
    a.newSequence(Tag.ScheduledProcedureStepSequence, 1).add(sps);
    return a;
  }

  @Test
  void matchesByAccession() {
    var m = WorklistLink.match(MppsFixtures.create(), List.of(
        entry("ACC0009", "P0009", "李四", "9.9", "SPS9"), entry("ACC0001", "P0001", "张三", "1.2.3.4", "X")));

    assertThat(m.matched()).isTrue();
    assertThat(m.by()).isEqualTo("accessionNumber");
    assertThat(m.accessionNumber()).isEqualTo("ACC0001");
    assertThat(m.patientId()).isEqualTo("P0001");
    assertThat(m.patientName()).isEqualTo("张三");
    assertThat(m.findings()).isEmpty();
  }

  @Test
  void fallsBackToSpsIdThenStudyUid() {
    var bySps = WorklistLink.match(MppsFixtures.create("WRONG", "P0001", "张三", "1.2.3.4"),
        List.of(entry("ACC0001", "P0001", "张三", "1.2.3.4", "SPS0001")));
    assertThat(bySps.by()).isEqualTo("scheduledProcedureStepId");

    var byStudy = WorklistLink.match(MppsFixtures.create("WRONG", "P0001", "张三", "1.2.3.4"),
        List.of(entry("ACC0001", "P0001", "张三", "1.2.3.4", "OTHER")));
    assertThat(byStudy.by()).isEqualTo("studyInstanceUid");
  }

  @Test
  void patientIdMismatchIsAnError() {
    var m = WorklistLink.match(MppsFixtures.create("ACC0001", "P9999", "张三", "1.2.3.4"),
        List.of(entry("ACC0001", "P0001", "张三", "1.2.3.4", "SPS0001")));

    assertThat(m.matched()).isTrue();
    assertThat(m.findings()).singleElement().satisfies(f -> {
      assertThat(f.level()).isEqualTo("error");
      assertThat(f.code()).isEqualTo("PATIENT_ID_MISMATCH");
      assertThat(f.messageZh()).containsPattern("\\p{IsHan}");
    });
  }

  /** 自由文本不带患者信息（MCP 遮蔽只按字段名处理），两边的值放在结构化字段中。 */
  @Test
  void mismatchMessagesCarryNoValues() {
    var m = WorklistLink.match(MppsFixtures.create("ACC0001", "P9999", "李四", "5.5.5"),
        List.of(entry("ACC0001", "P0001", "张三", "1.2.3.4", "SPS0001")));

    assertThat(m.findings()).hasSize(3).allSatisfy(f ->
        assertThat(f.messageZh()).doesNotContain("P9999", "P0001", "李四", "张三", "5.5.5", "1.2.3.4"));
    assertThat(m.findings()).filteredOn(f -> f.code().equals("PATIENT_ID_MISMATCH")).singleElement()
        .satisfies(f -> {
          assertThat(f.field()).isEqualTo("patientId");
          assertThat(f.mppsValue()).isEqualTo("P9999");
          assertThat(f.worklistValue()).isEqualTo("P0001");
        });
    assertThat(m.findings()).filteredOn(f -> f.code().equals("PATIENT_NAME_MISMATCH")).singleElement()
        .satisfies(f -> {
          assertThat(f.field()).isEqualTo("patientName");
          assertThat(f.mppsValue()).isEqualTo("李四");
          assertThat(f.worklistValue()).isEqualTo("张三");
        });
    assertThat(m.findings()).filteredOn(f -> f.code().equals("STUDY_UID_MISMATCH")).singleElement()
        .satisfies(f -> assertThat(f.field()).isEqualTo("studyInstanceUid"));
  }

  @Test
  void nameAndStudyMismatchAreErrors() {
    var m = WorklistLink.match(MppsFixtures.create("ACC0001", "P0001", "李四", "5.5.5"),
        List.of(entry("ACC0001", "P0001", "张三", "1.2.3.4", "SPS0001")));

    assertThat(m.findings()).extracting(MppsFinding::code)
        .containsExactlyInAnyOrder("PATIENT_NAME_MISMATCH", "STUDY_UID_MISMATCH");
  }

  @Test
  void noMatchIsUnscheduledWarning() {
    var m = WorklistLink.match(MppsFixtures.create("ACC7", "P7", "王五", "7.7"),
        List.of(entry("ACC0001", "P0001", "张三", "1.2.3.4", "SPS9")));

    assertThat(m.matched()).isFalse();
    assertThat(m.by()).isNull();
    assertThat(m.findings()).singleElement().satisfies(f -> {
      assertThat(f.level()).isEqualTo("warn");
      assertThat(f.code()).isEqualTo("UNSCHEDULED");
    });
  }

  @Test
  void twoAccessionHitsTakeFirstAndWarn() {
    var m = WorklistLink.match(MppsFixtures.create(), List.of(
        entry("ACC0001", "P0001", "张三", "1.2.3.4", "SPS0001"), entry("ACC0001", "P0002", "王芳", "8.8", "S2")));

    assertThat(m.matched()).isTrue();
    assertThat(m.findings()).singleElement().satisfies(f -> {
      assertThat(f.level()).isEqualTo("warn");
      assertThat(f.code()).isEqualTo("MULTIPLE_MATCHES");
    });
  }
}
