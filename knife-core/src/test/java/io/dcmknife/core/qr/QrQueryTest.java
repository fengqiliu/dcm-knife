package io.dcmknife.core.qr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.service.DicomServiceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QrQueryTest {
  static final String S1 = "1.2.40.1";
  static final String S2 = "1.2.40.2";
  static final String S3 = "1.2.40.3";

  @TempDir Path home;
  Path root;
  QrIndex index;
  QrQuery query;

  @BeforeEach
  void setUp() throws Exception {
    root = Files.createDirectories(home.resolve("received"));
    // P1 ZHANG^SAN：S1（CT，2 个实例）、S2（MR，1 个）；P2 LI^SI：S3（CT，两个序列共 3 个）
    write(TestDicom.ct().patient("ZHANG^SAN", "P1").study(S1).series(S1 + ".1").sop(S1 + ".1.1"), "20260115", 1);
    write(TestDicom.ct().patient("ZHANG^SAN", "P1").study(S1).series(S1 + ".1").sop(S1 + ".1.2"), "20260115", 2);
    write(TestDicom.mr().patient("ZHANG^SAN", "P1").study(S2).series(S2 + ".1").sop(S2 + ".1.1"), "20260301", 1);
    write(TestDicom.ct().patient("LI^SI", "P2").study(S3).series(S3 + ".1").sop(S3 + ".1.1"), "20261001", 1);
    write(TestDicom.ct().patient("LI^SI", "P2").study(S3).series(S3 + ".1").sop(S3 + ".1.2"), "20261001", 2);
    write(TestDicom.ct().patient("LI^SI", "P2").study(S3).series(S3 + ".2").sop(S3 + ".2.1"), "20261001", 1);
    index = QrIndex.open(AppPaths.resolve(home, null).indexDb());
    index.sync(root, p -> {}, () -> false);
    query = new QrQuery(index, root);
  }

  @AfterEach
  void close() {
    index.close();
  }

  private void write(TestDicom dicom, String date, int number) {
    var a = dicom.set(Tag.StudyDate, VR.DA, date).set(Tag.InstanceNumber, VR.IS, String.valueOf(number))
        .set(Tag.BodyPartExamined, VR.CS, "CHEST").attributes();
    dicom.write(root.resolve(a.getString(Tag.SOPInstanceUID) + ".dcm"));
  }

  private static Attributes keys(String level, Object... tagValue) {
    var keys = new Attributes();
    keys.setString(Tag.QueryRetrieveLevel, VR.CS, level);
    for (int i = 0; i < tagValue.length; i += 3) {
      keys.setString((int) tagValue[i], (VR) tagValue[i + 1], (String) tagValue[i + 2]);
    }
    return keys;
  }

  private static Map<String, Attributes> by(List<Attributes> rows, int tag) {
    return rows.stream().collect(Collectors.toMap(a -> a.getString(tag), Function.identity()));
  }

  @Test
  void patientLevelWildcardAndCounts() throws Exception {
    var rows = query.find(QrModel.PATIENT_ROOT, keys("PATIENT", Tag.PatientName, VR.PN, "zhang*",
        Tag.PatientID, VR.LO, "", Tag.NumberOfPatientRelatedStudies, VR.IS, ""));

    assertThat(rows).hasSize(1);
    assertThat(rows.getFirst().getString(Tag.PatientID)).isEqualTo("P1");
    assertThat(rows.getFirst().getInt(Tag.NumberOfPatientRelatedStudies, 0)).isEqualTo(2);
    assertThat(rows.getFirst().getString(Tag.QueryRetrieveLevel)).isEqualTo("PATIENT");
  }

  @Test
  void studyRootStudyLevelDateRange() throws Exception {
    var rows = by(query.find(QrModel.STUDY_ROOT, keys("STUDY", Tag.StudyDate, VR.DA, "20260101-20260630",
        Tag.StudyInstanceUID, VR.UI, "", Tag.ModalitiesInStudy, VR.CS, "", Tag.PatientName, VR.PN, "",
        Tag.NumberOfStudyRelatedInstances, VR.IS, "")), Tag.StudyInstanceUID);

    assertThat(rows).containsOnlyKeys(S1, S2);
    assertThat(rows.get(S1).getStrings(Tag.ModalitiesInStudy)).containsExactly("CT");
    assertThat(rows.get(S2).getStrings(Tag.ModalitiesInStudy)).containsExactly("MR");
    assertThat(rows.get(S1).getInt(Tag.NumberOfStudyRelatedInstances, 0)).isEqualTo(2);
    assertThat(rows.get(S1).getString(Tag.PatientName)).isEqualTo("ZHANG^SAN");
  }

  @Test
  void patientRootStudyLevelNeedsPatientId() {
    assertThatThrownBy(() -> query.find(QrModel.PATIENT_ROOT, keys("STUDY", Tag.StudyInstanceUID, VR.UI, "")))
        .isInstanceOfSatisfying(DicomServiceException.class,
            e -> assertThat(e.getStatus()).isEqualTo(Status.IdentifierDoesNotMatchSOPClass));
  }

  @Test
  void seriesRequiresStudyUid() {
    assertThatThrownBy(() -> query.find(QrModel.STUDY_ROOT, keys("SERIES", Tag.SeriesInstanceUID, VR.UI, "")))
        .isInstanceOfSatisfying(DicomServiceException.class,
            e -> assertThat(e.getStatus()).isEqualTo(Status.IdentifierDoesNotMatchSOPClass));
  }

  @Test
  void patientLevelNotInStudyRoot() {
    assertThatThrownBy(() -> query.find(QrModel.STUDY_ROOT, keys("PATIENT", Tag.PatientID, VR.LO, "")))
        .isInstanceOfSatisfying(DicomServiceException.class,
            e -> assertThat(e.getStatus()).isEqualTo(Status.IdentifierDoesNotMatchSOPClass));
  }

  @Test
  void seriesLevelCounts() throws Exception {
    var rows = by(query.find(QrModel.STUDY_ROOT, keys("SERIES", Tag.StudyInstanceUID, VR.UI, S3,
        Tag.SeriesInstanceUID, VR.UI, "", Tag.Modality, VR.CS, "",
        Tag.NumberOfSeriesRelatedInstances, VR.IS, "")), Tag.SeriesInstanceUID);

    assertThat(rows).containsOnlyKeys(S3 + ".1", S3 + ".2");
    assertThat(rows.get(S3 + ".1").getInt(Tag.NumberOfSeriesRelatedInstances, 0)).isEqualTo(2);
    assertThat(rows.get(S3 + ".1").getString(Tag.Modality)).isEqualTo("CT");
  }

  @Test
  void imageLevelReturnsSopUids() throws Exception {
    var rows = by(query.find(QrModel.STUDY_ROOT, keys("IMAGE", Tag.StudyInstanceUID, VR.UI, S1,
        Tag.SeriesInstanceUID, VR.UI, S1 + ".1", Tag.SOPInstanceUID, VR.UI, "", Tag.SOPClassUID, VR.UI, "",
        Tag.InstanceNumber, VR.IS, "")), Tag.SOPInstanceUID);

    assertThat(rows).containsOnlyKeys(S1 + ".1.1", S1 + ".1.2");
    assertThat(rows.get(S1 + ".1.2").getString(Tag.InstanceNumber)).isEqualTo("2");
    assertThat(rows.get(S1 + ".1.2").getString(Tag.SOPClassUID)).isEqualTo("1.2.840.10008.5.1.4.1.1.2");
  }

  @Test
  void chinesePatientNameMatchesAcrossCharsets() throws Exception {
    TestDicom.ct().charset("ISO_IR 192").patient("张三", "P3").write(root.resolve("cn.dcm"));
    index.sync(root, p -> {}, () -> false);
    var k = keys("PATIENT", Tag.PatientID, VR.LO, "");
    k.setString(Tag.SpecificCharacterSet, VR.CS, "GB18030");
    k.setString(Tag.PatientName, VR.PN, "张三");
    Attributes wire = QrIndex.decode(QrIndex.encode(k)); // 按 GB18030 字节收到的键

    var rows = query.find(QrModel.PATIENT_ROOT, wire);

    assertThat(rows).hasSize(1);
    assertThat(rows.getFirst().getString(Tag.PatientName)).isEqualTo("张三");
    assertThat(rows.getFirst().getString(Tag.SpecificCharacterSet)).isEqualTo("ISO_IR 192");
  }

  @Test
  void unsupportedKeyReturnedEmpty() throws Exception {
    var rows = query.find(QrModel.STUDY_ROOT, keys("STUDY", Tag.StudyInstanceUID, VR.UI, "",
        Tag.BodyPartExamined, VR.CS, "HEAD"));

    assertThat(rows).hasSize(3);
    assertThat(rows).allSatisfy(r -> {
      assertThat(r.contains(Tag.BodyPartExamined)).isTrue();
      assertThat(r.getString(Tag.BodyPartExamined)).isNull();
    });
  }

  @Test
  void studyLevelIgnoresSeriesKeyAndKeepsFullCounts() throws Exception {
    var rows = query.find(QrModel.STUDY_ROOT, keys("STUDY", Tag.StudyInstanceUID, VR.UI, S3,
        Tag.SeriesInstanceUID, VR.UI, S3 + ".1", Tag.NumberOfStudyRelatedSeries, VR.IS, "",
        Tag.NumberOfStudyRelatedInstances, VR.IS, ""));

    assertThat(rows).hasSize(1);
    assertThat(rows.getFirst().getInt(Tag.NumberOfStudyRelatedSeries, 0)).isEqualTo(2);
    assertThat(rows.getFirst().getInt(Tag.NumberOfStudyRelatedInstances, 0)).isEqualTo(3);
    assertThat(rows.getFirst().contains(Tag.SeriesInstanceUID)).isTrue();
    assertThat(rows.getFirst().getString(Tag.SeriesInstanceUID)).isNull();
  }

  @Test
  void studyLevelSeriesKeyMatchingNothingIsIgnored() throws Exception {
    var rows = query.find(QrModel.STUDY_ROOT, keys("STUDY", Tag.StudyInstanceUID, VR.UI, S1,
        Tag.SeriesInstanceUID, VR.UI, "9.9.9", Tag.SOPInstanceUID, VR.UI, "9.9.9.1"));

    assertThat(rows).extracting(r -> r.getString(Tag.StudyInstanceUID)).containsExactly(S1);
  }

  @Test
  void seriesLevelIgnoresSopInstanceKey() throws Exception {
    var rows = query.find(QrModel.STUDY_ROOT, keys("SERIES", Tag.StudyInstanceUID, VR.UI, S3,
        Tag.SeriesInstanceUID, VR.UI, S3 + ".1", Tag.SOPInstanceUID, VR.UI, S3 + ".1.2",
        Tag.NumberOfSeriesRelatedInstances, VR.IS, ""));

    assertThat(rows).hasSize(1);
    assertThat(rows.getFirst().getInt(Tag.NumberOfSeriesRelatedInstances, 0)).isEqualTo(2);
  }

  @Test
  void patientLevelIgnoresStudyAndSeriesKeys() throws Exception {
    var rows = query.find(QrModel.PATIENT_ROOT, keys("PATIENT", Tag.PatientID, VR.LO, "P1",
        Tag.StudyInstanceUID, VR.UI, S2, Tag.SeriesInstanceUID, VR.UI, S2 + ".1",
        Tag.NumberOfPatientRelatedStudies, VR.IS, "", Tag.NumberOfPatientRelatedInstances, VR.IS, ""));

    assertThat(rows).hasSize(1);
    assertThat(rows.getFirst().getInt(Tag.NumberOfPatientRelatedStudies, 0)).isEqualTo(2);
    assertThat(rows.getFirst().getInt(Tag.NumberOfPatientRelatedInstances, 0)).isEqualTo(3);
  }

  @Test
  void duplicateCopiesOfAnInstanceAreCountedOnce() throws Exception {
    Path copy = Files.createDirectories(root.resolve("copy")).resolve("dup.dcm");
    Files.copy(root.resolve(S1 + ".1.1.dcm"), copy);
    index.sync(root, p -> {}, () -> false);

    var patient = query.find(QrModel.PATIENT_ROOT, keys("PATIENT", Tag.PatientID, VR.LO, "P1",
        Tag.NumberOfPatientRelatedInstances, VR.IS, ""));
    var study = query.find(QrModel.STUDY_ROOT, keys("STUDY", Tag.StudyInstanceUID, VR.UI, S1,
        Tag.NumberOfStudyRelatedInstances, VR.IS, ""));
    var series = query.find(QrModel.STUDY_ROOT, keys("SERIES", Tag.StudyInstanceUID, VR.UI, S1,
        Tag.SeriesInstanceUID, VR.UI, S1 + ".1", Tag.NumberOfSeriesRelatedInstances, VR.IS, ""));
    var images = query.find(QrModel.STUDY_ROOT, keys("IMAGE", Tag.StudyInstanceUID, VR.UI, S1,
        Tag.SeriesInstanceUID, VR.UI, S1 + ".1", Tag.SOPInstanceUID, VR.UI, ""));

    assertThat(patient.getFirst().getInt(Tag.NumberOfPatientRelatedInstances, 0)).isEqualTo(3);
    assertThat(study.getFirst().getInt(Tag.NumberOfStudyRelatedInstances, 0)).isEqualTo(2);
    assertThat(series.getFirst().getInt(Tag.NumberOfSeriesRelatedInstances, 0)).isEqualTo(2);
    assertThat(images).hasSize(2);
    assertThat(query.locate(QrModel.STUDY_ROOT, keys("STUDY", Tag.StudyInstanceUID, VR.UI, S1))).hasSize(2);
  }

  @Test
  void upperLevelUniqueKeysStillFilter() throws Exception {
    assertThat(query.find(QrModel.STUDY_ROOT, keys("SERIES", Tag.StudyInstanceUID, VR.UI, S1,
        Tag.SeriesInstanceUID, VR.UI, S3 + ".1"))).isEmpty();
    assertThat(query.find(QrModel.PATIENT_ROOT, keys("STUDY", Tag.PatientID, VR.LO, "P2",
        Tag.StudyInstanceUID, VR.UI, S1))).isEmpty();
    assertThat(query.find(QrModel.PATIENT_ROOT, keys("STUDY", Tag.PatientID, VR.LO, "P1",
        Tag.StudyInstanceUID, VR.UI, ""))).hasSize(2);
  }

  @Test
  void locateUidList() throws Exception {
    var studies = query.locate(QrModel.STUDY_ROOT, keys("STUDY", Tag.StudyInstanceUID, VR.UI, S1 + "\\" + S3));
    var patient = query.locate(QrModel.PATIENT_ROOT, keys("PATIENT", Tag.PatientID, VR.LO, "P1"));

    assertThat(studies).hasSize(5);
    assertThat(patient).extracting(IndexedInstance::sopInstanceUid)
        .containsExactlyInAnyOrder(S1 + ".1.1", S1 + ".1.2", S2 + ".1.1");
    assertThat(patient).allSatisfy(i -> assertThat(i.path()).exists());
  }

  @Test
  void locateWithoutUniqueKeyFails() {
    assertThatThrownBy(() -> query.locate(QrModel.STUDY_ROOT, keys("STUDY")))
        .isInstanceOfSatisfying(DicomServiceException.class,
            e -> assertThat(e.getStatus()).isEqualTo(Status.IdentifierDoesNotMatchSOPClass));
  }

  @Test
  void locateRejectsWildcardUniqueKey() {
    for (var k : List.of(keys("STUDY", Tag.StudyInstanceUID, VR.UI, "*"),
        keys("PATIENT", Tag.PatientID, VR.LO, "P?"))) {
      assertThatThrownBy(() -> query.locate(QrModel.PATIENT_ROOT, k))
          .isInstanceOfSatisfying(DicomServiceException.class,
              e -> assertThat(e.getStatus()).isEqualTo(Status.IdentifierDoesNotMatchSOPClass));
    }
  }

  @Test
  void filesPutUnderSubdirectoryAreVisibleToParentRoot() throws Exception {
    Path incoming = Files.createDirectories(root.resolve("incoming"));
    index.put(incoming, TestDicom.ct().patient("WANG^WU", "P9").write(incoming.resolve("n.dcm")));

    var rows = query.find(QrModel.PATIENT_ROOT, keys("PATIENT", Tag.PatientID, VR.LO, "P9"));
    assertThat(rows).hasSize(1);
    assertThat(index.count(root)).isEqualTo(7);

    // 再按父目录同步时，这一行仍在（不被当作消失的文件删除）
    index.sync(root, p -> {}, () -> false);
    assertThat(query.find(QrModel.PATIENT_ROOT, keys("PATIENT", Tag.PatientID, VR.LO, "P9"))).hasSize(1);
  }

  @Test
  void siblingDirectoryWithCommonPrefixIsNotIncluded() throws Exception {
    Path sibling = Files.createDirectories(home.resolve("received-old"));
    index.put(sibling, TestDicom.ct().patient("OLD^ONE", "P8").write(sibling.resolve("o.dcm")));

    assertThat(query.find(QrModel.PATIENT_ROOT, keys("PATIENT", Tag.PatientID, VR.LO, "P8"))).isEmpty();
    assertThat(index.count(root)).isEqualTo(6);
  }

  @Test
  void modelFromSopClass() {
    assertThat(QrModel.ofFind("1.2.840.10008.5.1.4.1.2.1.1")).isEqualTo(QrModel.PATIENT_ROOT);
    assertThat(QrModel.ofMove("1.2.840.10008.5.1.4.1.2.2.2")).isEqualTo(QrModel.STUDY_ROOT);
    assertThat(QrModel.ofGet("1.2.840.10008.5.1.4.1.2.2.3")).isEqualTo(QrModel.STUDY_ROOT);
  }
}
