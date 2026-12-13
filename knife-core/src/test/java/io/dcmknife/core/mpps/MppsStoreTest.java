package io.dcmknife.core.mpps;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MppsStoreTest {
  @TempDir Path dir;

  @Test
  void createThenSetCompleted() {
    var store = new MppsStore(dir);

    MppsStore.Result c = store.create("1.2.9.1", MppsFixtures.create());
    assertThat(c.status()).isZero();
    assertThat(c.merged().getString(Tag.PerformedProcedureStepStatus)).isEqualTo("IN PROGRESS");
    MppsStore.Result s = store.set("1.2.9.1", MppsFixtures.complete());

    assertThat(s.status()).isZero();
    assertThat(s.merged().getString(Tag.PerformedProcedureStepStatus)).isEqualTo("COMPLETED");
    assertThat(s.merged().getString(Tag.PatientName)).isEqualTo("张三");
    assertThat(dir.resolve("1.2.9.1.dcm")).isRegularFile();
  }

  @Test
  void duplicateCreateIs0x0111() {
    var store = new MppsStore(dir);
    store.create("1.2.9.1", MppsFixtures.create());

    MppsStore.Result r = store.create("1.2.9.1", MppsFixtures.create());

    assertThat(r.status()).isEqualTo(0x0111);
    assertThat(r.messageZh()).containsPattern("\\p{IsHan}");
  }

  @Test
  void createNotInProgressIs0x0106() {
    Attributes a = MppsFixtures.create();
    a.setString(Tag.PerformedProcedureStepStatus, VR.CS, "COMPLETED");

    MppsStore.Result r = new MppsStore(dir).create("1.2.9.1", a);

    assertThat(r.status()).isEqualTo(0x0106);
    assertThat(r.messageZh()).containsPattern("\\p{IsHan}");
    assertThat(dir.resolve("1.2.9.1.dcm")).doesNotExist();
  }

  @Test
  void setUnknownIs0x0112() {
    MppsStore.Result r = new MppsStore(dir).set("1.2.9.9", MppsFixtures.complete());

    assertThat(r.status()).isEqualTo(0x0112);
    assertThat(r.messageZh()).containsPattern("\\p{IsHan}");
  }

  @Test
  void setAfterCompletedIs0x0110WithA310() {
    var store = new MppsStore(dir);
    store.create("1.2.9.1", MppsFixtures.create());
    store.set("1.2.9.1", MppsFixtures.complete());

    MppsStore.Result r = store.set("1.2.9.1", MppsFixtures.complete());

    assertThat(r.status()).isEqualTo(0x0110);
    assertThat(r.errorId()).isEqualTo(0xA310);
    assertThat(r.messageZh()).containsPattern("\\p{IsHan}");
  }

  @Test
  void setIllegalStatusIs0x0106() {
    var store = new MppsStore(dir);
    store.create("1.2.9.1", MppsFixtures.create());
    Attributes mods = new Attributes();
    mods.setString(Tag.PerformedProcedureStepStatus, VR.CS, "FINISHED");

    assertThat(store.set("1.2.9.1", mods).status()).isEqualTo(0x0106);
    assertThat(store.get("1.2.9.1").orElseThrow().getString(Tag.PerformedProcedureStepStatus))
        .isEqualTo("IN PROGRESS");
  }

  @Test
  void setReplacesWholeSequenceAndKeepsOthers() {
    var store = new MppsStore(dir);
    Attributes created = MppsFixtures.create();
    created.setSpecificCharacterSet("GB18030");
    store.create("1.2.9.2", MppsFixtures.roundTrip(created));
    Attributes first = MppsFixtures.complete();
    first.setString(Tag.PerformedProcedureStepStatus, VR.CS, "IN PROGRESS");
    store.set("1.2.9.2", MppsFixtures.roundTrip(first));
    // 第二次 N-SET 只带序列，字符集也与 N-CREATE 不同
    Attributes second = new Attributes();
    second.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 100");
    var seq = second.newSequence(Tag.PerformedSeriesSequence, 1);
    Attributes s = new Attributes();
    s.setString(Tag.SeriesInstanceUID, VR.UI, "9.9.9");
    s.setString(Tag.SeriesDescription, VR.LO, "Thorax é");
    seq.add(s);

    Attributes merged = store.set("1.2.9.2", MppsFixtures.roundTrip(second)).merged();

    assertThat(merged.getSequence(Tag.PerformedSeriesSequence)).hasSize(1);
    Attributes series = merged.getNestedDataset(Tag.PerformedSeriesSequence);
    assertThat(series.getString(Tag.SeriesInstanceUID)).isEqualTo("9.9.9");
    assertThat(series.getString(Tag.SeriesDescription)).isEqualTo("Thorax é");
    assertThat(merged.getString(Tag.PatientName)).isEqualTo("张三");
    assertThat(merged.getString(Tag.PerformedProcedureStepEndTime)).isEqualTo("093000");
    assertThat(merged.getNestedDataset(Tag.ScheduledStepAttributesSequence).getString(Tag.AccessionNumber))
        .isEqualTo("ACC0001");
    // 重新读入后中文和西文仍正确
    Attributes reloaded = new MppsStore(dir).get("1.2.9.2").orElseThrow();
    assertThat(reloaded.getString(Tag.PatientName)).isEqualTo("张三");
    assertThat(reloaded.getNestedDataset(Tag.PerformedSeriesSequence).getString(Tag.SeriesDescription))
        .isEqualTo("Thorax é");
  }

  @Test
  void reloadsFromDirAfterRestart() {
    new MppsStore(dir).create("1.2.9.1", MppsFixtures.create());

    var restarted = new MppsStore(dir);

    assertThat(restarted.size()).isEqualTo(1);
    assertThat(restarted.set("1.2.9.1", MppsFixtures.complete()).status()).isZero();
  }

  @Test
  void unsafeUidIsStoredUnderSafeFileName() throws Exception {
    var store = new MppsStore(dir.resolve("mpps"));
    String uid = "../../evil";

    assertThat(store.create(uid, MppsFixtures.create()).status()).isZero();

    try (var files = Files.list(dir.resolve("mpps"))) {
      assertThat(files.toList()).singleElement().satisfies(f -> {
        assertThat(f.getParent()).isEqualTo(dir.resolve("mpps"));
        assertThat(f.getFileName().toString()).doesNotContain("/").doesNotContain("\\").endsWith(".dcm");
      });
    }
    try (var files = Files.list(dir)) {
      assertThat(files.toList()).containsExactly(dir.resolve("mpps"));
    }
    assertThat(new MppsStore(dir.resolve("mpps")).get(uid)).isPresent();
  }
}
