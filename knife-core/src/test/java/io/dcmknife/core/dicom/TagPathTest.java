package io.dcmknife.core.dicom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TagPathTest {
  @ParameterizedTest
  @ValueSource(strings = {"PatientName", "00100010", "(0010,0010)", "0010,0010", " (0010,0010) "})
  void sameTag(String s) {
    assertThat(TagPath.parse(s).leafTag()).isEqualTo(Tag.PatientName);
  }

  @Test
  void nestedSet() {
    var a = new Attributes();
    TagPath.parse("ScheduledProcedureStepSequence[0].Modality").set(a, "CT");
    assertThat(a.getNestedDataset(Tag.ScheduledProcedureStepSequence).getString(Tag.Modality))
        .isEqualTo("CT");
    assertThat(TagPath.parse("ScheduledProcedureStepSequence[0].Modality").get(a)).isEqualTo("CT");
  }

  @Test
  void privateNeedsHex() {
    assertThatThrownBy(() -> TagPath.parse("NoSuchKeyword"))
        .isInstanceOf(KnifeException.class)
        .extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "  ", "Seq[x].Modality", "0010,001", "(0010,0010", "PatientName:XX",
      "PatientName.Modality", "PatientName[-1]"})
  void malformedIsInvalidArgument(String s) {
    assertThatThrownBy(() -> TagPath.parse(s))
        .isInstanceOf(KnifeException.class)
        .extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
  }

  @Test
  void multiValueSetSplitsOnBackslashAndGetJoins() {
    var a = new Attributes();
    TagPath.parse("ImageType").set(a, "ORIGINAL\\PRIMARY\\AXIAL");
    assertThat(a.getStrings(Tag.ImageType)).containsExactly("ORIGINAL", "PRIMARY", "AXIAL");
    assertThat(TagPath.parse("ImageType").get(a)).isEqualTo("ORIGINAL\\PRIMARY\\AXIAL");
  }

  @Test
  void privateHexWithVrSuffix() {
    var a = new Attributes();
    TagPath p = TagPath.parse("00091001:LO");
    assertThat(p.leafTag()).isEqualTo(0x00091001);
    p.set(a, "hello");
    assertThat(a.getVR(0x00091001)).isEqualTo(VR.LO);
    assertThat(p.get(a)).isEqualTo("hello");
  }

  @Test
  void removeLeafAndMissingPathsAreHarmless() {
    var a = new Attributes();
    a.setString(Tag.PatientName, VR.PN, "张三");
    TagPath.parse("PatientName").remove(a);
    assertThat(a.contains(Tag.PatientName)).isFalse();
    TagPath.parse("ScheduledProcedureStepSequence[0].Modality").remove(a);
    assertThat(a.contains(Tag.ScheduledProcedureStepSequence)).isFalse();
    assertThat(TagPath.parse("ScheduledProcedureStepSequence[2].Modality").get(a)).isNull();
  }

  @Test
  void sequenceIndexBeyondNextItemIsRejected() {
    var a = new Attributes();
    assertThatThrownBy(() -> TagPath.parse("ScheduledProcedureStepSequence[3].Modality").set(a, "CT"))
        .isInstanceOf(KnifeException.class)
        .extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
  }
}
