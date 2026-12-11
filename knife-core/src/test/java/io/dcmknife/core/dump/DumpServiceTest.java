package io.dcmknife.core.dump;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DumpServiceTest {
  @Test
  void dumpShowsSequencePrivateAndBulk(@TempDir Path d) {
    var dicom = TestDicom.ct().privateTag("ACME", 0x00091001, VR.LO, "x");
    var item = new Attributes();
    item.setString(Tag.Modality, VR.CS, "MR");
    dicom.attributes().newSequence(Tag.ScheduledProcedureStepSequence, 1).add(item);
    Path f = dicom.write(d.resolve("影像 数据/张三.dcm")); // Review Focus 3

    DumpResult r = new DumpService().dump(f, DumpOptions.defaults());

    assertThat(r.path()).isEqualTo(f.toString());
    assertThat(r.fileMeta().transferSyntaxUid()).isEqualTo(UID.ExplicitVRLittleEndian);
    assertThat(r.fileMeta().transferSyntaxName()).isNotBlank();
    assertThat(r.fileMeta().mediaStorageSopClassUid()).isEqualTo(UID.CTImageStorage);
    assertThat(r.dataset()).anySatisfy(n -> {
      assertThat(n.tag()).isEqualTo("(0009,1001)");
      assertThat(n.privateCreator()).isEqualTo("ACME");
      assertThat(n.values()).containsExactly("x");
    });
    assertThat(r.dataset()).anySatisfy(n -> {
      assertThat(n.tag()).isEqualTo("(7FE0,0010)");
      assertThat(n.bulkData()).contains("像素数据").contains("128");
      assertThat(n.values()).isEmpty();
    });
    assertThat(r.dataset()).anySatisfy(n -> {
      assertThat(n.keyword()).isEqualTo("ScheduledProcedureStepSequence");
      assertThat(n.vr()).isEqualTo("SQ");
      assertThat(n.items()).singleElement().satisfies(items ->
          assertThat(items).anySatisfy(c -> {
            assertThat(c.keyword()).isEqualTo("Modality");
            assertThat(c.values()).containsExactly("MR");
          }));
    });
    assertThat(r.dataset()).anySatisfy(n -> {
      assertThat(n.keyword()).isEqualTo("PatientName");
      assertThat(n.length()).isEqualTo("TEST^PATIENT".length());
    });
  }

  @Test
  void decodesChineseWithDeclaredCharsetAndTruncatesLongValues(@TempDir Path d) {
    Path f = TestDicom.ct().charset("ISO_IR 192").patient("张三", "P1")
        .set(Tag.StudyDescription, VR.LO, "A".repeat(50)).write(d.resolve("a.dcm"));
    DumpResult r = new DumpService().dump(f, new DumpOptions(10, false));
    assertThat(r.dataset()).anySatisfy(n -> {
      assertThat(n.keyword()).isEqualTo("PatientName");
      assertThat(n.values()).containsExactly("张三");
    });
    assertThat(r.dataset()).anySatisfy(n -> {
      assertThat(n.keyword()).isEqualTo("StudyDescription");
      assertThat(n.values()).containsExactly("AAAAAAAAAA…");
    });
  }

  @Test
  void charsetCheckFillsReportOnlyWhenRequested(@TempDir Path d) {
    Path f = TestDicom.writeRawText(d.resolve("a.dcm"), "ISO_IR 100", Tag.PatientName, VR.PN,
        "张三".getBytes(java.nio.charset.Charset.forName("GB18030")));
    assertThat(new DumpService().dump(f, DumpOptions.defaults()).charset()).isNull();
    var report = new DumpService().dump(f, new DumpOptions(64, true)).charset();
    assertThat(report.verdict()).isEqualTo(io.dcmknife.core.charset.CharsetReport.Verdict.MISMATCH_SUSPECTED);
    assertThat(report.suggested()).isEqualTo("GB18030");
  }

  @Test
  void nonDicomIsNotDicomError(@TempDir Path d) throws IOException {
    Path f = Files.writeString(d.resolve("readme.txt"), "hello");
    assertThatThrownBy(() -> new DumpService().dump(f, DumpOptions.defaults()))
        .isInstanceOf(KnifeException.class)
        .extracting("code").isEqualTo(ErrorCode.NOT_DICOM);
  }

  @Test
  void missingFileIsFileNotFound(@TempDir Path d) {
    assertThatThrownBy(() -> new DumpService().dump(d.resolve("nope.dcm"), DumpOptions.defaults()))
        .isInstanceOf(KnifeException.class)
        .extracting("code").isEqualTo(ErrorCode.FILE_NOT_FOUND);
  }
}
