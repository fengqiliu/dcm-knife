package io.dcmknife.core.scp;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReceivedFileWriterTest {
  @Test
  void layoutAndDuplicate(@TempDir Path t) throws Exception {
    var ds = TestDicom.ct().patient("张三", "P/1").attributes();
    var fmi = ds.createFileMetaInformation(UID.ExplicitVRLittleEndian);
    var writer = new ReceivedFileWriter(t.resolve("影像 recv"));
    var w = writer.write(fmi, ds, ds.getString(Tag.PatientID), ds.getString(Tag.StudyInstanceUID),
        ds.getString(Tag.SeriesInstanceUID), ds.getString(Tag.SOPInstanceUID));
    Path expected = t.resolve("影像 recv/P_1/" + ds.getString(Tag.StudyInstanceUID) + "/"
        + ds.getString(Tag.SeriesInstanceUID) + "/" + ds.getString(Tag.SOPInstanceUID) + ".dcm");
    assertThat(w.path()).isEqualTo(expected);
    assertThat(w.duplicate()).isFalse();
    assertThat(TestDicom.readFmi(expected).getString(Tag.TransferSyntaxUID)).isEqualTo(UID.ExplicitVRLittleEndian);
    assertThat(TestDicom.read(expected).getString(Tag.PatientID)).isEqualTo("P/1");
    var again = writer.write(fmi, ds, "P/1", ds.getString(Tag.StudyInstanceUID),
        ds.getString(Tag.SeriesInstanceUID), ds.getString(Tag.SOPInstanceUID));
    assertThat(again.duplicate()).isTrue();
    try (var files = Files.list(expected.getParent())) {
      assertThat(files).containsExactly(expected);
    }
  }

  @Test
  void missingPatientId(@TempDir Path t) throws Exception {
    var ds = TestDicom.ct().attributes();
    var w = new ReceivedFileWriter(t).write(ds.createFileMetaInformation(UID.ExplicitVRLittleEndian), ds,
        null, "1.2", "1.3", "1.4");
    assertThat(w.path()).isEqualTo(t.resolve("_NO_PATIENT_ID_/1.2/1.3/1.4.dcm"));
  }
}
