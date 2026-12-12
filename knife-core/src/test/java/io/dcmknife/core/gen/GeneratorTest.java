package io.dcmknife.core.gen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.qr.QrIndex;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import org.dcm4che3.data.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GeneratorTest {
  @TempDir Path root;

  @ParameterizedTest
  @ValueSource(strings = {"CT", "MR", "CR", "DX", "US"})
  void generatesQueryableHierarchy(String modality) throws Exception {
    Path output = root.resolve("测试");
    var req = new Generator.Request("builtin:" + modality, output, 2, 3, 4, "P{n}", "合成^{n}");
    assertThat(new Generator().run(req, EventSink.NOOP, StopSignal.NEVER).succeeded()).isEqualTo(24);
    var studies = new HashSet<String>();
    var series = new HashSet<String>();
    var instances = new HashSet<String>();
    try (var files = Files.list(output)) {
      for (var path : files.toList()) {
        var ds = TestDicom.read(path);
        assertThat(ds.getString(Tag.Modality)).isEqualTo(modality);
        assertThat(ds.getString(Tag.PatientName)).startsWith("合成^");
        assertThat(ds.getBytes(Tag.PixelData)).hasSize(8192);
        studies.add(ds.getString(Tag.StudyInstanceUID));
        series.add(ds.getString(Tag.SeriesInstanceUID));
        String uid = ds.getString(Tag.SOPInstanceUID);
        assertThat(TestDicom.readFmi(path).getString(Tag.MediaStorageSOPInstanceUID)).isEqualTo(uid);
        instances.add(uid);
      }
    }
    assertThat(studies).hasSize(2);
    assertThat(series).hasSize(6);
    assertThat(instances).hasSize(24);
    try (var index = QrIndex.open(root.resolve("index.db"))) {
      assertThat(index.sync(output, p -> {}, () -> false).indexed()).isEqualTo(24);
      assertThat(index.sync(output, p -> {}, () -> false).unchanged()).isEqualTo(24);
    }
  }

  @Test
  void fileTemplatePreservesPixelsAndStopKeepsCompletedFiles() throws Exception {
    var template = TestDicom.ct().sop("1.2.3.4").write(root.resolve("src.dcm"));
    var original = Files.readAllBytes(template);
    var req = new Generator.Request(template.toString(), root.resolve("out"), 1, 1, 3, "NEW", null);
    var stop = new StopSignal();
    var summary = new Generator().run(req, event -> stop.stop(), stop);
    assertThat(summary.succeeded()).isOne();
    assertThat(Files.readAllBytes(template)).isEqualTo(original);
    try (var files = Files.list(req.output())) {
      var ds = TestDicom.read(files.findFirst().orElseThrow());
      assertThat(ds.getString(Tag.PatientID)).isEqualTo("NEW");
      assertThat(ds.getString(Tag.SOPInstanceUID)).isNotEqualTo("1.2.3.4");
      assertThat(ds.getBytes(Tag.PixelData)).isEqualTo(TestDicom.read(template).getBytes(Tag.PixelData));
    }
  }

  @Test
  void rejectsExcessiveOrInvalidQuantities() {
    for (int count : new int[]{0, -1, 50001, Integer.MAX_VALUE}) {
      assertThatThrownBy(() -> new Generator.Request("builtin:CT", root, 2, 1, count, null, null))
          .isInstanceOf(KnifeException.class);
    }
  }
}
