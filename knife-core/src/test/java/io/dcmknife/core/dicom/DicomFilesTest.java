package io.dcmknife.core.dicom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DicomFilesTest {
  @Test
  void mixedDirectory(@TempDir Path d) throws IOException { // Review Focus 4
    TestDicom.ct().write(d.resolve("a.dcm"));
    Files.writeString(d.resolve("readme.txt"), "hi");
    Files.createFile(d.resolve("zero.dcm"));
    TestDicom.writeDicomdir(d.resolve("DICOMDIR"));
    var infos = DicomFiles.walk(List.of(d)).map(DicomFiles::probe).toList();
    assertThat(infos).hasSize(4);
    assertThat(infos).filteredOn(DicomFileInfo::dicom).hasSize(2);
    assertThat(infos).filteredOn(DicomFileInfo::dicomdir).singleElement()
        .extracting(i -> i.path().getFileName().toString()).isEqualTo("DICOMDIR");
    assertThat(infos).filteredOn(i -> !i.dicom())
        .extracting(DicomFileInfo::notDicomReason).allMatch(r -> r != null && !r.isBlank());
  }

  @Test
  void walkIsRecursiveAndSortedAcrossChinesePaths(@TempDir Path d) {
    Path b = TestDicom.ct().write(d.resolve("影像 数据/b.dcm"));
    Path a = TestDicom.ct().write(d.resolve("影像 数据/a.dcm"));
    Path top = TestDicom.ct().write(d.resolve("0.dcm"));
    Path single = TestDicom.mr().write(d.resolve("x/单个.dcm"));
    assertThat(DicomFiles.walk(List.of(d.resolve("影像 数据"), single)).toList())
        .containsExactly(a, b, single);
    assertThat(DicomFiles.walk(List.of(d)).toList()).containsExactly(top, single, a, b);
  }

  @Test
  void missingInputIsFileNotFound(@TempDir Path d) {
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> DicomFiles.walk(List.of(d.resolve("不存在"))))
        .extracting(KnifeException::code).isEqualTo(ErrorCode.FILE_NOT_FOUND);
  }

  @Test
  void probeReadsUidsFromFileMeta(@TempDir Path d) {
    Path f = TestDicom.mr().sop("1.2.3.4").write(d.resolve("mr.dcm"));
    DicomFileInfo info = DicomFiles.probe(f);
    assertThat(info.dicom()).isTrue();
    assertThat(info.dicomdir()).isFalse();
    assertThat(info.sopClassUid()).isEqualTo(UID.MRImageStorage);
    assertThat(info.sopInstanceUid()).isEqualTo("1.2.3.4");
    assertThat(info.transferSyntaxUid()).isEqualTo(UID.ExplicitVRLittleEndian);
    assertThat(info.size()).isEqualTo(f.toFile().length());
    assertThat(info.notDicomReason()).isNull();
  }

  @Test
  void probeAcceptsImplicitLittleEndianWithoutPreamble(@TempDir Path d) throws IOException {
    var attrs = TestDicom.ct().sop("1.2.3.5").attributes();
    Path f = d.resolve("raw.dcm");
    try (var out = new DicomOutputStream(Files.newOutputStream(f), UID.ImplicitVRLittleEndian)) {
      out.writeDataset(null, attrs);
    }
    DicomFileInfo info = DicomFiles.probe(f);
    assertThat(info.dicom()).isTrue();
    assertThat(info.sopInstanceUid()).isEqualTo("1.2.3.5");
    assertThat(info.transferSyntaxUid()).isEqualTo(UID.ImplicitVRLittleEndian);
  }

  @Test
  void probeRejectsDatasetWithoutSopClass(@TempDir Path d) {
    var dicom = TestDicom.ct();
    dicom.attributes().remove(Tag.SOPClassUID);
    dicom.set(Tag.PatientID, VR.LO, "X");
    Path f = d.resolve("nosop.dcm");
    try (var out = new DicomOutputStream(Files.newOutputStream(f), UID.ImplicitVRLittleEndian)) {
      out.writeDataset(null, dicom.attributes());
    } catch (IOException e) {
      throw new AssertionError(e);
    }
    DicomFileInfo info = DicomFiles.probe(f);
    assertThat(info.dicom()).isFalse();
    assertThat(info.notDicomReason()).isNotBlank();
  }
}
