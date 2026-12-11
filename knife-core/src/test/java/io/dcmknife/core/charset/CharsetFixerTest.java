package io.dcmknife.core.charset;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import java.nio.charset.Charset;
import java.nio.file.Path;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CharsetFixerTest {
  static final Charset GB18030 = Charset.forName("GB18030");
  static final byte[] GB = "张三".getBytes(GB18030);

  @Test
  void fixToUtf8RoundTrips(@TempDir Path d) throws Exception {
    Attributes src = TestDicom.read(
        TestDicom.writeRawText(d.resolve("in.dcm"), "ISO_IR 100", Tag.PatientName, VR.PN, GB));
    Attributes fixed = CharsetFixer.fix(src, "GB18030", "ISO_IR 192");
    Attributes back = TestDicom.read(TestDicom.writeAttributes(d.resolve("out.dcm"), fixed));
    assertThat(back.getStrings(Tag.SpecificCharacterSet)).containsExactly("ISO_IR 192");
    assertThat(back.getString(Tag.PatientName)).isEqualTo("张三");
    assertThat(back.getBytes(Tag.PatientName)).isEqualTo("张三".getBytes(UTF_8));
    assertThat(back.getBytes(Tag.PixelData)).hasSize(128);
    assertThat(src.getStrings(Tag.SpecificCharacterSet)).containsExactly("ISO_IR 100");
  }

  @Test
  void fixToGb18030HandlesMultiValueAndNestedItems(@TempDir Path d) throws Exception {
    var dicom = TestDicom.ct().charset("ISO_IR 192").patient("张三^丰", "P1")
        .set(Tag.OtherPatientNames, VR.PN, "李四", "王五");
    var item = new Attributes();
    item.setString(Tag.RequestedProcedureDescription, VR.LO, "胸部平扫");
    dicom.attributes().newSequence(Tag.RequestAttributesSequence, 1).add(item);
    Attributes src = TestDicom.read(dicom.write(d.resolve("in.dcm")));

    Attributes fixed = CharsetFixer.fix(src, "ISO_IR 192", "GB18030");
    Attributes back = TestDicom.read(TestDicom.writeAttributes(d.resolve("out.dcm"), fixed));
    assertThat(back.getString(Tag.SpecificCharacterSet)).isEqualTo("GB18030");
    assertThat(back.getBytes(Tag.PatientName)).startsWith("张三^丰".getBytes(GB18030)); // 奇数长度补空格
    assertThat(back.getStrings(Tag.OtherPatientNames)).containsExactly("李四", "王五");
    assertThat(back.getNestedDataset(Tag.RequestAttributesSequence)
        .getString(Tag.RequestedProcedureDescription)).isEqualTo("胸部平扫");
  }

  @Test
  void gbkTrailByteBackslashIsNotAValueSeparator(@TempDir Path d) {
    // “乗” 在 GBK 中为 81 5C，第二个字节是反斜杠
    byte[] raw = "乗".getBytes(Charset.forName("GBK"));
    assertThat(raw[1]).isEqualTo((byte) '\\');
    Attributes src = TestDicom.read(
        TestDicom.writeRawText(d.resolve("in.dcm"), "ISO_IR 100", Tag.InstitutionName, VR.LO, raw));
    Attributes fixed = CharsetFixer.fix(src, "GBK", "ISO_IR 192");
    assertThat(fixed.getStrings(Tag.InstitutionName)).containsExactly("乗");
  }

  @Test
  void targetMustBeUtf8OrGb18030() {
    assertThatThrownBy(() -> CharsetFixer.fix(new Attributes(), "GB18030", "GBK"))
        .isInstanceOf(KnifeException.class).extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
  }
}
