package io.dcmknife.cli;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CharsetCommandTest {
  static final byte[] GB = "张三".getBytes(Charset.forName("GB18030"));

  private static Path gbFile(Path dir) {
    return TestDicom.writeRawText(dir.resolve("影像 数据/张三.dcm"), "ISO_IR 100", Tag.PatientName, VR.PN, GB);
  }

  @Test
  void fixRequiresOutput(@TempDir Path d) {
    Path f = gbFile(d);
    var r = CliHarness.run("charset", "fix", f.toString(), "--from", "gb18030", "--to", "utf8",
        "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }

  @Test
  void checkJsonValid(@TempDir Path d) {
    Path f = gbFile(d);
    TestDicom.ct().patient("ZHANG^SAN", "P1").write(d.resolve("影像 数据/ascii.dcm"));
    var r = CliHarness.run("charset", "check", d.resolve("影像 数据").toString(), "--format", "json");
    assertThat(r.exitCode()).isZero();
    var j = r.stdoutJson();
    ContractAssertions.assertValid("charset", j);
    assertThat(j.at("/ok").asBoolean()).isTrue();
    assertThat(j.at("/result/total").asInt()).isEqualTo(2);
    assertThat(j.at("/result/mismatched").asInt()).isEqualTo(1);
    assertThat(j.at("/warnings/0/code").asText()).isEqualTo("CHARSET_MISMATCH");
    assertThat(r.stdout()).contains(f.toString().replace("\\", "\\\\"));
  }

  @Test
  void checkJsonlStreamsFileEventsAndCountsUnreadable(@TempDir Path d) throws IOException {
    gbFile(d);
    Files.writeString(d.resolve("影像 数据/readme.txt"), "hi");
    var r = CliHarness.run("charset", "check", d.resolve("影像 数据").toString(), "--format", "jsonl");
    assertThat(r.exitCode()).isEqualTo(1);
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("charset", l));
    assertThat(lines).extracting(l -> l.path("event").asText()).containsExactly("file_error", "file", "result");
    var last = r.lastJsonLine();
    ContractAssertions.assertValid("charset", last);
    assertThat(last.at("/error/code").asText()).isEqualTo("PARTIAL_FAILURE");
    assertThat(last.at("/result/mismatched").asInt()).isEqualTo(1);
  }

  @Test
  void checkAllAsciiHasNoWarning(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    var j = CliHarness.run("charset", "check", f.toString(), "--format", "json").stdoutJson();
    ContractAssertions.assertValid("charset", j);
    assertThat(j.at("/warnings")).isEmpty();
    assertThat(j.at("/result/files/0/report/verdict").asText()).isEqualTo("NO_NON_ASCII");
  }

  @Test
  void checkTextShowsCandidateDecodings(@TempDir Path d) {
    Path f = gbFile(d);
    var r = CliHarness.run("charset", "check", f.toString());
    assertThat(r.exitCode()).isZero();
    assertThat(r.stdout()).contains("GB18030", "张三", "D5 C5 C8 FD", "PatientName");
    assertThat(r.stderr()).contains("警告");
  }

  @Test
  void fixToOutputDirJsonContract(@TempDir Path d) throws IOException {
    Path f = gbFile(d);
    Files.writeString(d.resolve("影像 数据/readme.txt"), "hi");
    Path out = d.resolve("输出 目录");
    var r = CliHarness.run("charset", "fix", d.resolve("影像 数据").toString(), "--from", "gb18030",
        "--to", "utf8", "-o", out.toString(), "--format", "json");
    assertThat(r.exitCode()).isZero();
    var j = r.stdoutJson();
    ContractAssertions.assertValid("charset", j);
    assertThat(j.at("/result/succeeded").asInt()).isEqualTo(1);
    assertThat(j.at("/result/skipped").asInt()).isEqualTo(1);
    var fixed = TestDicom.read(out.resolve("张三.dcm"));
    assertThat(fixed.getString(Tag.SpecificCharacterSet)).isEqualTo("ISO_IR 192");
    assertThat(fixed.getBytes(Tag.PatientName)).isEqualTo("张三".getBytes(UTF_8));
    assertThat(TestDicom.read(f).getString(Tag.SpecificCharacterSet)).isEqualTo("ISO_IR 100");
  }

  @Test
  void fixInPlaceJsonlStreamsBatchEvents(@TempDir Path d) {
    Path f = gbFile(d);
    var r = CliHarness.run("charset", "fix", f.toString(), "--from", "GB18030", "--to", "ISO_IR 192",
        "--in-place", "--format", "jsonl");
    assertThat(r.exitCode()).isZero();
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("batch", l));
    assertThat(lines).extracting(l -> l.path("event").asText()).containsExactly("file_done", "progress", "result");
    assertThat(f.resolveSibling("张三.dcm.bak")).exists();
    assertThat(TestDicom.read(f).getString(Tag.PatientName)).isEqualTo("张三");
  }

  @Test
  void fixRejectsUnsupportedTarget(@TempDir Path d) {
    Path f = gbFile(d);
    var r = CliHarness.run("charset", "fix", f.toString(), "--from", "gb18030", "--to", "gbk",
        "-o", d.resolve("o").toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }
}
