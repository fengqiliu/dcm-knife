package io.dcmknife.core.mpps;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.Charset;
import java.util.List;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MppsCheckerTest {

  @Test
  void completeMppsHasNoFindings() {
    assertThat(MppsChecker.check("create", MppsFixtures.create())).isEmpty();
    Attributes done = MppsFixtures.create();
    done.addAll(MppsFixtures.complete());
    assertThat(MppsChecker.check("set", done)).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({
      "00400253, MISSING_PPS_ID",
      "00400241, MISSING_STATION_AET",
      "00400244, MISSING_START_DATE",
      "00400245, MISSING_START_TIME",
      "00080060, MISSING_MODALITY",
      "00400270, MISSING_SCHEDULED_STEP"})
  void eachMissingType1AttributeIsAnError(String tagHex, String code) {
    Attributes a = MppsFixtures.create();
    a.remove(Integer.parseUnsignedInt(tagHex, 16));

    List<MppsFinding> findings = MppsChecker.check("create", a);

    assertThat(findings).singleElement().satisfies(f -> {
      assertThat(f.level()).isEqualTo("error");
      assertThat(f.code()).isEqualTo(code);
      assertThat(f.messageZh()).containsPattern("\\p{IsHan}");
    });
  }

  @Test
  void scheduledStepWithoutStudyUidIsAnError() {
    Attributes a = MppsFixtures.create();
    a.getNestedDataset(Tag.ScheduledStepAttributesSequence).remove(Tag.StudyInstanceUID);

    assertThat(MppsChecker.check("create", a)).extracting(MppsFinding::code).containsExactly("MISSING_STUDY_UID");
  }

  @Test
  void completedWithoutEndTimeIsAnError() {
    Attributes a = MppsFixtures.create();
    a.addAll(MppsFixtures.complete());
    a.setNull(Tag.PerformedProcedureStepEndTime, VR.TM);

    assertThat(MppsChecker.check("set", a)).singleElement().satisfies(f -> {
      assertThat(f.level()).isEqualTo("error");
      assertThat(f.code()).isEqualTo("MISSING_END_DATETIME");
    });
  }

  @Test
  void completedWithoutSeriesIsAWarning() {
    Attributes a = MppsFixtures.create();
    a.addAll(MppsFixtures.complete());
    a.newSequence(Tag.PerformedSeriesSequence, 0);

    assertThat(MppsChecker.check("set", a)).singleElement().satisfies(f -> {
      assertThat(f.level()).isEqualTo("warn");
      assertThat(f.code()).isEqualTo("EMPTY_PERFORMED_SERIES");
    });
  }

  @Test
  void discontinuedWithoutSeriesIsFine() {
    Attributes a = MppsFixtures.create();
    a.addAll(MppsFixtures.complete());
    a.setString(Tag.PerformedProcedureStepStatus, VR.CS, "DISCONTINUED");
    a.newSequence(Tag.PerformedSeriesSequence, 0);

    assertThat(MppsChecker.check("set", a)).isEmpty();
  }

  @Test
  void charsetMismatchIsReported() {
    Attributes raw = new Attributes();
    raw.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    raw.setBytes(Tag.PatientName, VR.PN, "张三".getBytes(Charset.forName("GB18030")));

    assertThat(MppsChecker.charset(raw)).hasValueSatisfying(f -> {
      assertThat(f.code()).isEqualTo("CHARSET_MISMATCH");
      assertThat(f.level()).isEqualTo("error");
    });
    assertThat(MppsChecker.charset(MppsFixtures.roundTrip(MppsFixtures.create()))).isEmpty();
  }
}
