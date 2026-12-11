package io.dcmknife.core.anon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.deident.DeIdentifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AnonServiceTest {
  @TempDir Path d;
  private AppPaths paths;
  private AnonService service;

  @BeforeEach
  void setUp() {
    paths = AppPaths.resolve(d.resolve("home"), null);
    service = new AnonService(paths);
  }

  private AnonOptions opts() {
    return new AnonOptions(d.resolve("out"), false, null, null, false, null);
  }

  private static List<Path> listDicom(Path dir) throws IOException {
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(p -> p.toString().endsWith(".dcm")).sorted().toList();
    }
  }

  private static List<List<String>> readCsv(Path csv) throws IOException {
    byte[] bytes = Files.readAllBytes(csv);
    assertThat(Arrays.copyOf(bytes, 3)).containsExactly(0xEF, 0xBB, 0xBF);
    String text = new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
    return text.lines().map(l -> List.of(l.split(",", -1))).toList();
  }

  @Test
  void consistentUidRemapKeepsHierarchy() throws IOException {
    String study = TestDicom.newUid();
    TestDicom.ct().study(study).series(TestDicom.newUid()).write(d.resolve("in/a.dcm"));
    TestDicom.ct().study(study).series(TestDicom.newUid()).write(d.resolve("in/b.dcm"));
    var r = service.run(List.of(d.resolve("in")), opts(), EventSink.NOOP);
    assertThat(r.summary().succeeded()).isEqualTo(2);
    var outs = listDicom(d.resolve("out")).stream().map(TestDicom::read).toList();
    assertThat(outs).hasSize(2);
    String newStudy = outs.get(0).getString(Tag.StudyInstanceUID);
    assertThat(outs).extracting(a -> a.getString(Tag.StudyInstanceUID)).containsOnly(newStudy)
        .doesNotContain(study);
    assertThat(outs).extracting(a -> a.getString(Tag.SeriesInstanceUID)).doesNotHaveDuplicates();
    // 映射表中的 UID 替换值与 DeIdentifier.remapUID 一致
    String expected = new DeIdentifier(DeIdentifier.Option.BasicApplicationConfidentialityProfile).remapUID(study);
    assertThat(newStudy).isEqualTo(expected);
    assertThat(readCsv(r.mappingFile())).contains(List.of("StudyInstanceUID", study, expected));
    Path first = listDicom(d.resolve("out")).get(0);
    assertThat(TestDicom.readFmi(first).getString(Tag.MediaStorageSOPInstanceUID))
        .isEqualTo(TestDicom.read(first).getString(Tag.SOPInstanceUID));
  }

  @Test
  void samePatientSameReplacement() throws IOException {
    TestDicom.ct().charset("ISO_IR 192").patient("张三", "P1").write(d.resolve("in/1.dcm"));
    TestDicom.ct().charset("ISO_IR 192").patient("张三", "P1").write(d.resolve("in/2.dcm"));
    TestDicom.ct().charset("ISO_IR 192").patient("李四", "P2").write(d.resolve("in/3.dcm"));
    var r = service.run(List.of(d.resolve("in")), opts(), EventSink.NOOP);
    var outs = listDicom(d.resolve("out")).stream().map(TestDicom::read).toList();
    assertThat(outs).extracting(a -> a.getString(Tag.PatientID))
        .containsExactlyInAnyOrder("ANON000001", "ANON000001", "ANON000002");
    assertThat(outs).extracting(a -> a.getString(Tag.PatientName))
        .containsExactlyInAnyOrder("ANON^000001", "ANON^000001", "ANON^000002");
    var rows = readCsv(r.mappingFile());
    assertThat(rows.get(0)).containsExactly("field", "original", "replacement");
    assertThat(rows).containsOnlyOnce(List.of("PatientID", "P1", "ANON000001"));
    assertThat(rows).contains(List.of("PatientName", "张三", "ANON^000001"), List.of("PatientID", "P2", "ANON000002"));
  }

  @Test
  void customPatterns() throws IOException {
    TestDicom.ct().patient("张三", "P1").write(d.resolve("in/1.dcm"));
    service.run(List.of(d.resolve("in")),
        new AnonOptions(d.resolve("out"), false, "TEST^{n}", "T{n}", false, null), EventSink.NOOP);
    var out = TestDicom.read(listDicom(d.resolve("out")).get(0));
    assertThat(out.getString(Tag.PatientName)).isEqualTo("TEST^000001");
    assertThat(out.getString(Tag.PatientID)).isEqualTo("T000001");
  }

  @Test
  void outputFileNamesContainNoPhi() throws IOException {
    TestDicom.ct().charset("ISO_IR 192").patient("张三", "P1").write(d.resolve("in/张三/张三_CT.dcm"));
    service.run(List.of(d.resolve("in")), opts(), EventSink.NOOP);
    try (var s = Files.walk(d.resolve("out"))) {
      assertThat(s.map(Path::toString)).noneMatch(p -> p.contains("张三") || p.contains("P1"));
    }
    Path f = listDicom(d.resolve("out")).get(0);
    Attributes a = TestDicom.read(f);
    assertThat(d.resolve("out").relativize(f).toString().replace('\\', '/')).isEqualTo(
        a.getString(Tag.StudyInstanceUID) + "/" + a.getString(Tag.SeriesInstanceUID) + "/"
            + a.getString(Tag.SOPInstanceUID) + ".dcm");
  }

  @Test
  void mappingCsvWrittenOutsideOutputDir() throws IOException {
    TestDicom.ct().patient("张三", "P1").write(d.resolve("in/1.dcm"));
    var r = service.run(List.of(d.resolve("in")), opts(), EventSink.NOOP);
    assertThat(r.mappingFile()).startsWith(paths.anon());
    assertThat(r.mappingFile().getFileName().toString()).matches("\\d{8}-\\d{6}-mapping\\.csv");
    assertThat(readCsv(r.mappingFile())).contains(List.of("PatientID", "P1", "ANON000001"));
  }

  @Test
  void mappingInsideOutputDirIsRejected() {
    assertThatThrownBy(() -> service.run(List.of(d.resolve("in")),
        new AnonOptions(d.resolve("out"), false, null, null, false, d.resolve("out/m.csv")), EventSink.NOOP))
        .isInstanceOf(KnifeException.class).extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
  }

  @Test
  void privateRemovedUnlessKept() throws IOException {
    TestDicom.ct().privateTag("ACME", 0x00091001, VR.LO, "secret").write(d.resolve("in/1.dcm"));
    service.run(List.of(d.resolve("in")), opts(), EventSink.NOOP);
    assertThat(TestDicom.read(listDicom(d.resolve("out")).get(0)).contains(0x00091001)).isFalse();

    service.run(List.of(d.resolve("in")),
        new AnonOptions(d.resolve("out2"), false, null, null, true, null), EventSink.NOOP);
    Attributes kept = TestDicom.read(listDicom(d.resolve("out2")).get(0));
    assertThat(kept.getString("ACME", 0x00091001)).isEqualTo("secret");
  }

  @Test
  void dicomdirSkipped() throws IOException { // Review Focus 4
    TestDicom.ct().write(d.resolve("in/1.dcm"));
    TestDicom.writeDicomdir(d.resolve("in/DICOMDIR"));
    var r = service.run(List.of(d.resolve("in")), opts(), EventSink.NOOP);
    assertThat(r.summary().succeeded()).isEqualTo(1);
    assertThat(r.summary().skipped()).isEqualTo(1);
    assertThat(r.summary().failures()).singleElement().extracting(f -> f.code()).isEqualTo("SKIPPED_DICOMDIR");
  }

  @Test
  void keepUids() throws IOException {
    String study = TestDicom.newUid();
    TestDicom.ct().study(study).write(d.resolve("in/1.dcm"));
    service.run(List.of(d.resolve("in")), new AnonOptions(d.resolve("out"), true, null, null, false, null),
        EventSink.NOOP);
    assertThat(TestDicom.read(listDicom(d.resolve("out")).get(0)).getString(Tag.StudyInstanceUID))
        .isEqualTo(study);
  }
}
