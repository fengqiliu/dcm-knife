package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DumpCommandTest {

  private static Path mixedDir(Path temp) throws IOException {
    Path dir = temp.resolve("影像 数据");
    TestDicom.ct().patient("张三", "P1").charset("ISO_IR 192").write(dir.resolve("a.dcm"));
    TestDicom.mr().write(dir.resolve("sub/b.dcm"));
    Files.writeString(dir.resolve("readme.txt"), "hi");
    return dir;
  }

  @Test
  void jsonSingleFileValid(@TempDir Path temp) {
    Path f = TestDicom.ct().privateTag("ACME", 0x00091001, VR.LO, "x")
        .write(temp.resolve("影像 数据/张三.dcm"));
    var r = CliHarness.run("dump", f.toString(), "--format", "json");
    assertThat(r.exitCode()).isZero();
    var j = r.stdoutJson();
    ContractAssertions.assertValid("dump", j);
    assertThat(j.at("/result/path").asText()).isEqualTo(f.toString());
    assertThat(j.at("/result/fileMeta/transferSyntaxUid").asText()).isEqualTo("1.2.840.10008.1.2.1");
  }

  @Test
  void jsonSingleNonDicomIsNotDicomExit1(@TempDir Path temp) throws IOException {
    Path f = Files.writeString(temp.resolve("readme.txt"), "hi");
    var r = CliHarness.run("dump", f.toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(1);
    ContractAssertions.assertEnvelopeValid(r.stdoutJson());
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("NOT_DICOM");
  }

  @Test
  void jsonMultipleFilesHasFilesTotalFailed(@TempDir Path temp) throws IOException {
    Path dir = mixedDir(temp);
    var r = CliHarness.run("dump", dir.toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(1);
    var j = r.stdoutJson();
    ContractAssertions.assertValid("dump", j);
    assertThat(j.at("/error/code").asText()).isEqualTo("PARTIAL_FAILURE");
    assertThat(j.at("/result/total").asInt()).isEqualTo(3);
    assertThat(j.at("/result/failed").asInt()).isEqualTo(1);
    assertThat(j.at("/result/files")).hasSize(3);
  }

  @Test
  void jsonlStreamsOneEventPerFileAndContinuesOnBadFile(@TempDir Path temp) throws IOException {
    Path dir = mixedDir(temp);
    var r = CliHarness.run("dump", dir.toString(), "--format", "jsonl");
    var lines = r.stdoutJsonLines();
    assertThat(lines).filteredOn(l -> l.path("event").asText().equals("file")).hasSize(2);
    assertThat(lines).filteredOn(l -> l.path("event").asText().equals("file_error")).singleElement()
        .satisfies(l -> {
          assertThat(l.path("path").asText()).endsWith("readme.txt");
          assertThat(l.path("code").asText()).isEqualTo("NOT_DICOM");
        });
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("dump", l));
    var last = lines.get(lines.size() - 1);
    ContractAssertions.assertValid("dump", last);
    assertThat(last.at("/result/failed").asInt()).isEqualTo(1);
    assertThat(last.at("/result/total").asInt()).isEqualTo(3);
    assertThat(r.exitCode()).isEqualTo(1);
  }

  @Test
  void jsonlAllGoodExitsZero(@TempDir Path temp) {
    Path f = TestDicom.ct().write(temp.resolve("a.dcm"));
    var r = CliHarness.run("dump", f.toString(), "--format", "jsonl");
    assertThat(r.exitCode()).isZero();
    var lines = r.stdoutJsonLines();
    assertThat(lines).hasSize(2);
    ContractAssertions.assertEventValid("dump", lines.get(0));
    assertThat(lines.get(1).at("/result/failed").asInt()).isZero();
  }

  @Test
  void jsonModeOverLimitSuggestsJsonl(@TempDir Path temp) throws IOException {
    Path dir = Files.createDirectories(temp.resolve("many"));
    for (int i = 0; i < 1001; i++) {
      Files.createFile(dir.resolve("f" + i + ".dcm"));
    }
    var r = CliHarness.run("dump", dir.toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("TOO_MANY_FILES_FOR_JSON");
    assertThat(r.stdoutJson().at("/error/hint").asText()).contains("--format jsonl");
  }

  @Test
  void textSingleFileShowsTreeWithSequenceLevels(@TempDir Path temp) {
    var dicom = TestDicom.ct().patient("张三", "P1").charset("ISO_IR 192");
    var item = new Attributes();
    item.setString(Tag.Modality, VR.CS, "MR");
    dicom.attributes().newSequence(Tag.ScheduledProcedureStepSequence, 1).add(item);
    Path f = dicom.write(temp.resolve("a.dcm"));
    var r = CliHarness.run("dump", f.toString());
    assertThat(r.exitCode()).isZero();
    assertThat(r.stdout()).contains("(0010,0010) PN", "张三", "ScheduledProcedureStepSequence",
        ">(0008,0060) CS", "像素数据");
  }

  @Test
  void textMultipleFilesSeparatedAndSummarized(@TempDir Path temp) throws IOException {
    Path dir = mixedDir(temp);
    var r = CliHarness.run("dump", dir.toString());
    assertThat(r.exitCode()).isEqualTo(1);
    assertThat(r.stdout()).contains("a.dcm", "b.dcm", "readme.txt", "────", "共 3 个文件", "失败 1 个");
  }

  @Test
  void missingInputIsFileNotFound(@TempDir Path temp) {
    var r = CliHarness.run("dump", temp.resolve("不存在").toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("FILE_NOT_FOUND");
  }
}
