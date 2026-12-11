package io.dcmknife.core.edit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EditServiceTest {
  private final EditService service = new EditService();

  private static Map<TagPath, String> sets(String... kv) {
    Map<TagPath, String> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put(TagPath.parse(kv[i]), kv[i + 1]);
    }
    return m;
  }

  @Test
  void setDeleteToOutputDirPreservingRelativePath(@TempDir Path d) {
    Path in = TestDicom.ct().patient("A", "P1").write(d.resolve("in/子目录/a.dcm"));
    var s = service.run(new EditRequest(List.of(d.resolve("in")), sets("PatientID", "P2"),
        List.of(TagPath.parse("PatientName")), d.resolve("out 目录"), false), EventSink.NOOP);
    assertThat(s.succeeded()).isEqualTo(1);
    Attributes out = TestDicom.read(d.resolve("out 目录/子目录/a.dcm"));
    assertThat(out.getString(Tag.PatientID)).isEqualTo("P2");
    assertThat(out.contains(Tag.PatientName)).isFalse();
    assertThat(TestDicom.read(in).getString(Tag.PatientID)).isEqualTo("P1"); // 原文件不变
  }

  @Test
  void inPlaceKeepsBak(@TempDir Path d) {
    Path f = TestDicom.ct().patient("A", "P1").write(d.resolve("a.dcm"));
    var req = new EditRequest(List.of(f), sets("PatientID", "P2"), List.of(), null, true);
    service.run(req, EventSink.NOOP);
    assertThat(d.resolve("a.dcm.bak")).exists();
    assertThat(TestDicom.read(f).getString(Tag.PatientID)).isEqualTo("P2");
    service.run(req, EventSink.NOOP);
    assertThat(d.resolve("a.dcm.bak.1")).exists();
  }

  @Test
  void changingSopInstanceUidUpdatesFileMeta(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    service.run(new EditRequest(List.of(f), sets("SOPInstanceUID", "1.2.3.4"), List.of(),
        d.resolve("out"), false), EventSink.NOOP);
    assertThat(TestDicom.readFmi(d.resolve("out/a.dcm")).getString(Tag.MediaStorageSOPInstanceUID))
        .isEqualTo("1.2.3.4");
  }

  @Test
  void continuesAfterBadFile(@TempDir Path d) throws IOException {
    TestDicom.ct().write(d.resolve("in/a.dcm"));
    Files.writeString(d.resolve("in/b.txt"), "hi");
    List<KnifeEvent> events = new ArrayList<>();
    var s = service.run(new EditRequest(List.of(d.resolve("in")), sets("PatientID", "P2"), List.of(),
        d.resolve("out"), false), events::add);
    assertThat(s.succeeded()).isEqualTo(1);
    assertThat(s.skipped()).isEqualTo(1);
    assertThat(s.failures()).singleElement().extracting(f -> f.code()).isEqualTo("NOT_DICOM");
    assertThat(events).extracting(KnifeEvent::event).contains("file_done", "progress");
  }

  @Test
  void nestedPathAndMultiValue(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    service.run(new EditRequest(List.of(f), sets("RequestAttributesSequence[0].RequestedProcedureID", "RP1",
        "ImageType", "ORIGINAL\\PRIMARY"), List.of(), d.resolve("out"), false), EventSink.NOOP);
    Attributes out = TestDicom.read(d.resolve("out/a.dcm"));
    assertThat(out.getNestedDataset(Tag.RequestAttributesSequence).getString(Tag.RequestedProcedureID))
        .isEqualTo("RP1");
    assertThat(out.getStrings(Tag.ImageType)).containsExactly("ORIGINAL", "PRIMARY");
  }

  @Test
  void chineseValueInUtf8DeclaredFile(@TempDir Path d) throws IOException {
    Path f = TestDicom.ct().charset("ISO_IR 192").write(d.resolve("a.dcm"));
    service.run(new EditRequest(List.of(f), sets("PatientName", "张三"), List.of(), d.resolve("out"), false),
        EventSink.NOOP);
    assertThat(TestDicom.read(d.resolve("out/a.dcm")).getBytes(Tag.PatientName))
        .isEqualTo("张三".getBytes(UTF_8));
  }

  @Test
  void chineseValueInUndeclaredAsciiFileDeclaresUtf8(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    var s = service.run(new EditRequest(List.of(f), sets("PatientName", "张三"), List.of(),
        d.resolve("out"), false), EventSink.NOOP);
    assertThat(s.succeeded()).isEqualTo(1);
    Attributes out = TestDicom.read(d.resolve("out/a.dcm"));
    assertThat(out.getString(Tag.SpecificCharacterSet)).isEqualTo("ISO_IR 192");
    assertThat(out.getString(Tag.PatientName)).isEqualTo("张三");
  }

  @Test
  void chineseValueNotRepresentableInDeclaredCharsetFailsThatFile(@TempDir Path d) {
    Path f = TestDicom.ct().charset("ISO_IR 100").write(d.resolve("a.dcm"));
    var s = service.run(new EditRequest(List.of(f), sets("PatientName", "张三"), List.of(),
        d.resolve("out"), false), EventSink.NOOP);
    assertThat(s.failed()).isEqualTo(1);
    assertThat(s.failures()).singleElement().satisfies(x -> {
      assertThat(x.code()).isEqualTo("INVALID_ARGUMENT");
      assertThat(x.message()).contains("ISO_IR 100").contains("charset fix");
    });
    assertThat(d.resolve("out/a.dcm")).doesNotExist();
  }
}
