package io.dcmknife.core.charset;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.charset.CharsetReport.Verdict;
import io.dcmknife.testing.TestDicom;
import java.nio.charset.Charset;
import java.nio.file.Path;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.SpecificCharacterSet;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CharsetDiagnoserTest {
  static final byte[] GB = "张三".getBytes(Charset.forName("GB18030"));

  @TempDir Path dir;
  private int n;

  private Path rawFile(String declared, int tag, VR vr, byte[] raw) {
    return TestDicom.writeRawText(dir.resolve("f" + n++ + ".dcm"), declared, tag, vr, raw);
  }

  private CharsetReport diagnose(Path file) {
    return CharsetDiagnoser.diagnose(TestDicom.read(file));
  }

  private CharsetReport diagnose(TestDicom dicom) {
    return diagnose(dicom.write(dir.resolve("t" + n++ + ".dcm")));
  }

  @Test
  void latin1DeclaredButGbBytes() {
    var r = diagnose(rawFile("ISO_IR 100", Tag.PatientName, VR.PN, GB));
    assertThat(r.verdict()).isEqualTo(Verdict.MISMATCH_SUSPECTED);
    assertThat(r.suggested()).isEqualTo("GB18030");
    assertThat(r.declared()).containsExactly("ISO_IR 100");
    var field = r.fields().get(0);
    assertThat(field.decodings().get("GB18030")).isEqualTo("张三");
    assertThat(field.keyword()).isEqualTo("PatientName");
    assertThat(field.rawHex()).isEqualTo("D5 C5 C8 FD");
    assertThat(field.validIn()).contains("GB18030", "GBK", "ISO_IR 100");
    assertThat(r.messageZh()).contains("声明").contains("GB18030");
  }

  @Test
  void undeclaredUtf8() {
    var r = diagnose(rawFile(null, Tag.PatientName, VR.PN, "张三".getBytes(UTF_8)));
    assertThat(r.verdict()).isEqualTo(Verdict.UNDECLARED_NON_ASCII);
    assertThat(r.suggested()).isEqualTo("ISO_IR 192");
    assertThat(r.declared()).isEmpty();
  }

  @Test
  void declaredUtf8ButGbBytes() {
    var r = diagnose(rawFile("ISO_IR 192", Tag.PatientName, VR.PN, GB));
    assertThat(r.verdict()).isEqualTo(Verdict.MISMATCH_SUSPECTED);
    assertThat(r.suggested()).isEqualTo("GB18030");
  }

  @Test
  void latin1DeclaredButUtf8BytesSuggestsUtf8() {
    var r = diagnose(rawFile("ISO_IR 100", Tag.PatientName, VR.PN, "张三丰".getBytes(UTF_8)));
    assertThat(r.verdict()).isEqualTo(Verdict.MISMATCH_SUSPECTED);
    assertThat(r.suggested()).isEqualTo("ISO_IR 192");
  }

  @Test
  void ir58EscapeDetected() {
    byte[] ir58 = SpecificCharacterSet.valueOf("", "ISO 2022 IR 58").encode("张三", "^=\\");
    var r = diagnose(rawFile("ISO_IR 100", Tag.PatientName, VR.PN, ir58));
    assertThat(r.verdict()).isEqualTo(Verdict.MISMATCH_SUSPECTED);
    assertThat(r.suggested()).isEqualTo("ISO 2022 IR 58");
    assertThat(r.fields().get(0).decodings().get("ISO 2022 IR 58")).isEqualTo("张三");
  }

  @Test
  void consistentGb18030IsOk() {
    assertThat(diagnose(TestDicom.ct().charset("GB18030").patient("张三", "P1")).verdict())
        .isEqualTo(Verdict.OK);
  }

  @Test
  void consistentIr58IsOk() {
    assertThat(diagnose(TestDicom.ct().charset("", "ISO 2022 IR 58").patient("张三", "P1")).verdict())
        .isEqualTo(Verdict.OK);
  }

  @Test
  void asciiOnly() {
    var r = diagnose(TestDicom.ct().patient("ZHANG^SAN", "P1"));
    assertThat(r.verdict()).isEqualTo(Verdict.NO_NON_ASCII);
    assertThat(r.fields()).isEmpty();
    assertThat(r.suggested()).isNull();
  }

  @Test
  void nestedSequenceFieldsAreChecked() {
    var dicom = TestDicom.ct().charset("ISO_IR 192");
    var item = new Attributes();
    item.setBytes(Tag.RequestedProcedureDescription, VR.LO, GB);
    dicom.attributes().newSequence(Tag.RequestAttributesSequence, 1).add(item);
    var r = diagnose(dicom);
    assertThat(r.verdict()).isEqualTo(Verdict.MISMATCH_SUSPECTED);
    assertThat(r.fields()).singleElement().satisfies(f -> {
      assertThat(f.tag()).isEqualTo("(0040,0275)[0].(0032,1060)");
      assertThat(f.keyword()).isEqualTo("RequestAttributesSequence[0].RequestedProcedureDescription");
      assertThat(f.decodings().get("GB18030")).isEqualTo("张三");
    });
  }
}
