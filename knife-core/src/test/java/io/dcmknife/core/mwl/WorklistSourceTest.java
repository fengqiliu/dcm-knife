package io.dcmknife.core.mwl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import org.dcm4che3.data.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorklistSourceTest {
  @Test
  void csvWithBom(@TempDir Path d) throws Exception {
    Path csv = d.resolve("wl.csv");
    String text = "\uFEFFpatientName,patientId,accessionNumber,modality,scheduledStartDate\n"
        + "张三,P1,A1,CT,20261211\n"
        + "\"李,四\",P2,A2,MR,20261212\n";
    Files.write(csv, text.getBytes(StandardCharsets.UTF_8));
    var entries = new WorklistSource(csv).entries();
    assertThat(entries).hasSize(2);
    assertThat(entries.get(0).getString(Tag.PatientName)).isEqualTo("张三");
    assertThat(entries.get(0).getString(Tag.SpecificCharacterSet)).isEqualTo("ISO_IR 192");
    assertThat(entries.get(1).getString(Tag.PatientName)).isEqualTo("李,四");
    assertThat(entries.get(1).getNestedDataset(Tag.ScheduledProcedureStepSequence).getString(Tag.Modality))
        .isEqualTo("MR");
  }

  @Test
  void malformedJsonPointsToLocation(@TempDir Path d) throws Exception {
    Path json = Files.writeString(d.resolve("wl.json"), "[\n  {\"patientName\": \"张三\",\n  oops\n]");
    assertThatThrownBy(() -> new WorklistSource(json).entries())
        .isInstanceOf(KnifeException.class)
        .satisfies(e -> {
          assertThat(((KnifeException) e).code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
          assertThat(e.getMessage()).contains("第 3 行");
        });
  }

  @Test
  void unknownCsvColumnIsReportedWithLine(@TempDir Path d) throws Exception {
    Path csv = Files.writeString(d.resolve("wl.csv"), "patientName,nosuch\nA,B\n");
    assertThatThrownBy(() -> new WorklistSource(csv).entries())
        .isInstanceOf(KnifeException.class)
        .hasMessageContaining("nosuch");
  }

  @Test
  void stableStudyUidWhenMissing(@TempDir Path d) throws Exception {
    Path json = Files.writeString(d.resolve("wl.json"),
        "[{\"patientName\":\"A\",\"patientId\":\"P1\",\"accessionNumber\":\"ACC1\"}]");
    String first = new WorklistSource(json).entries().get(0).getString(Tag.StudyInstanceUID);
    String second = new WorklistSource(json).entries().get(0).getString(Tag.StudyInstanceUID);
    assertThat(first).isNotBlank().isEqualTo(second).startsWith("2.25.");
  }

  @Test
  void reloadsOnlyWhenModified(@TempDir Path d) throws Exception {
    Path json = Files.writeString(d.resolve("wl.json"), "[{\"patientId\":\"P1\"}]");
    var source = new WorklistSource(json);
    assertThat(source.entries()).hasSize(1);
    Files.writeString(json, "[{\"patientId\":\"P1\"},{\"patientId\":\"P2\"}]");
    Files.setLastModifiedTime(json, FileTime.fromMillis(Files.getLastModifiedTime(json).toMillis() + 2000));
    assertThat(source.entries()).hasSize(2);
  }

  @Test
  void sampleHasThreeEntriesWithChineseAndToday(@TempDir Path d) throws Exception {
    Path f = d.resolve("mwl/worklist.json");
    WorklistSource.writeSample(f);
    var entries = new WorklistSource(f).entries();
    assertThat(entries).hasSize(3);
    String today = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
    assertThat(entries).anySatisfy(a -> assertThat(a.getString(Tag.PatientName)).matches(".*\\p{IsHan}.*"));
    assertThat(entries).extracting(a -> a.getNestedDataset(Tag.ScheduledProcedureStepSequence).getString(Tag.Modality))
        .contains("CT", "MR");
    assertThat(entries).allSatisfy(a -> assertThat(a.getNestedDataset(Tag.ScheduledProcedureStepSequence)
        .getString(Tag.ScheduledProcedureStepStartDate)).isEqualTo(today));
  }

  @Test
  void missingFileIsFileNotFound(@TempDir Path d) {
    assertThatThrownBy(() -> new WorklistSource(d.resolve("none.json")).entries())
        .extracting("code").isEqualTo(ErrorCode.FILE_NOT_FOUND);
  }
}
