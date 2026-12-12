package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.dcm4che3.data.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class EditCommandTest {
  @Test
  void requiresOutputOrInPlace(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    var r = CliHarness.run("edit", f.toString(), "--set", "PatientID=X", "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }

  @Test
  void requiresSomeChange(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    var r = CliHarness.run("edit", f.toString(), "-o", d.resolve("o").toString(), "--format", "json");
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }

  @Test
  void badTagPathOrSetSyntaxIsInvalidArgument(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    var bad = CliHarness.run("edit", f.toString(), "--set", "NoSuchKeyword=1", "-o",
        d.resolve("o").toString(), "--format", "json");
    assertThat(bad.exitCode()).isEqualTo(2);
    assertThat(bad.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
    var noEquals = CliHarness.run("edit", f.toString(), "--set", "PatientID", "-o",
        d.resolve("o").toString(), "--format", "json");
    assertThat(noEquals.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }

  @Test
  void jsonContract(@TempDir Path d) throws IOException {
    Path in = d.resolve("影像 数据");
    TestDicom.ct().patient("A", "P1").write(in.resolve("张三/a.dcm"));
    Files.writeString(in.resolve("readme.txt"), "hi");
    Path out = d.resolve("输出 目录");
    var r = CliHarness.run("edit", in.toString(), "--set", "PatientID=P2", "--set", "PatientName=李四",
        "--del", "AccessionNumber", "-o", out.toString(), "--format", "json");
    assertThat(r.exitCode()).isZero();
    var j = r.stdoutJson();
    ContractAssertions.assertValid("edit", j);
    assertThat(j.at("/result/succeeded").asInt()).isEqualTo(1);
    assertThat(j.at("/result/skipped").asInt()).isEqualTo(1);
    var edited = TestDicom.read(out.resolve("张三/a.dcm"));
    assertThat(edited.getString(Tag.PatientID)).isEqualTo("P2");
    assertThat(edited.getString(Tag.PatientName)).isEqualTo("李四");
    assertThat(edited.contains(Tag.AccessionNumber)).isFalse();
  }

  @Test
  void existingOutputIsBackedUpAndReportedInJsonl(@TempDir Path d) {
    Path in = TestDicom.ct().patient("A", "P1").write(d.resolve("series1/IM00001"));
    TestDicom.ct().patient("B", "P9").write(d.resolve("series2/IM00001"));
    var r = CliHarness.run("edit", in.toString(), "--set", "PatientID=P2", "-o", d.resolve("series2").toString(),
        "--format", "jsonl");
    assertThat(r.exitCode()).as(r.stderr()).isZero();
    var done = r.stdoutJsonLines().getFirst();
    ContractAssertions.assertEventValid("batch", done);
    assertThat(done.path("backup").asText()).isEqualTo(d.resolve("series2/IM00001.bak").toString());
    assertThat(TestDicom.read(d.resolve("series2/IM00001.bak")).getString(Tag.PatientID)).isEqualTo("P9");
  }

  @Test
  void jsonlEventsAndPartialFailureExit1(@TempDir Path d) {
    Path ok = TestDicom.ct().write(d.resolve("in/a.dcm"));
    TestDicom.ct().charset("ISO_IR 100").write(d.resolve("in/b.dcm"));
    var r = CliHarness.run("edit", d.resolve("in").toString(), "--set", "PatientName=张三", "-o",
        d.resolve("out").toString(), "--format", "jsonl");
    assertThat(r.exitCode()).isEqualTo(1);
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("batch", l));
    assertThat(lines).extracting(l -> l.path("event").asText())
        .containsExactly("file_done", "file_error", "progress", "result");
    var last = r.lastJsonLine();
    ContractAssertions.assertValid("edit", last);
    assertThat(last.at("/error/code").asText()).isEqualTo("PARTIAL_FAILURE");
    assertThat(lines.get(0).path("path").asText()).isEqualTo(ok.toString());
  }

  @Test
  void textInPlaceSummary(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    var r = CliHarness.run("edit", f.toString(), "--set", "PatientID=P9", "--in-place");
    assertThat(r.exitCode()).isZero();
    assertThat(r.stdout()).contains("成功 1 个");
    assertThat(TestDicom.read(f).getString(Tag.PatientID)).isEqualTo("P9");
    assertThat(d.resolve("a.dcm.bak")).exists();
  }
}
