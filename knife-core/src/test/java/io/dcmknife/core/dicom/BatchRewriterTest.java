package io.dcmknife.core.dicom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BatchRewriterTest {
  private static final BatchRewriter.Transform SET_PATIENT_ID = ds -> {
    var copy = new Attributes(ds);
    copy.setString(Tag.PatientID, VR.LO, "P2");
    return copy;
  };

  @Test
  void outputDirPreservesRelativePathsAndLeavesOriginals(@TempDir Path d) throws IOException {
    Path in = TestDicom.ct().patient("张三", "P1").write(d.resolve("in/子目录/a.dcm"));
    Path single = TestDicom.mr().write(d.resolve("单个 文件.dcm"));
    List<KnifeEvent> events = new ArrayList<>();
    BatchSummary s = BatchRewriter.run(
        new BatchRewriter.Target(List.of(d.resolve("in"), single), d.resolve("out 目录"), false),
        SET_PATIENT_ID, events::add);

    assertThat(s.total()).isEqualTo(2);
    assertThat(s.succeeded()).isEqualTo(2);
    assertThat(s.failed()).isZero();
    Path out = d.resolve("out 目录/子目录/a.dcm");
    assertThat(TestDicom.read(out).getString(Tag.PatientID)).isEqualTo("P2");
    assertThat(TestDicom.read(out).getBytes(Tag.PixelData)).hasSize(128);
    assertThat(TestDicom.read(d.resolve("out 目录/单个 文件.dcm")).getString(Tag.PatientID)).isEqualTo("P2");
    assertThat(TestDicom.read(in).getString(Tag.PatientID)).isEqualTo("P1");
    assertThat(events).extracting(KnifeEvent::event).containsExactly("file_done", "file_done", "progress");
    assertThat(events.get(0).data()).containsEntry("path", in.toString()).containsEntry("output", out.toString());
    assertThat(events.get(2).data()).containsEntry("done", 2).containsEntry("total", 2).containsEntry("failed", 0);
  }

  @Test
  void outputDirAliasingInputDirIsRejected(@TempDir Path d) throws Exception {
    Path f = TestDicom.ct().patient("A", "P1").write(d.resolve("data/a.dcm"));
    byte[] before = Files.readAllBytes(f);
    Path alias = aliasOf(d.resolve("data"), d.resolve("alias"));
    List<KnifeEvent> events = new ArrayList<>();

    BatchSummary s = BatchRewriter.run(new BatchRewriter.Target(List.of(f), alias, false), SET_PATIENT_ID,
        events::add);

    assertThat(s.succeeded()).isZero();
    assertThat(s.failures()).singleElement()
        .satisfies(failure -> assertThat(failure.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT.name()));
    assertThat(Files.readAllBytes(f)).isEqualTo(before);
  }

  @Test
  void existingOutputFileIsBackedUpBeforeReplacing(@TempDir Path d) throws IOException {
    Path f = TestDicom.ct().patient("A", "P1").write(d.resolve("series1/IM00001"));
    Path other = TestDicom.ct().patient("B", "P9").write(d.resolve("series2/IM00001"));
    List<KnifeEvent> events = new ArrayList<>();

    BatchSummary s = BatchRewriter.run(new BatchRewriter.Target(List.of(f), d.resolve("series2"), false),
        SET_PATIENT_ID, events::add);

    assertThat(s.succeeded()).isEqualTo(1);
    assertThat(TestDicom.read(other).getString(Tag.PatientID)).isEqualTo("P2");
    Path backup = d.resolve("series2/IM00001.bak");
    assertThat(TestDicom.read(backup).getString(Tag.PatientID)).isEqualTo("P9");
    assertThat(events.get(0).data()).containsEntry("backup", backup.toString());
  }

  @Test
  void newOutputFileHasNoBackup(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    List<KnifeEvent> events = new ArrayList<>();

    BatchRewriter.run(new BatchRewriter.Target(List.of(f), d.resolve("out"), false), SET_PATIENT_ID, events::add);

    assertThat(events.get(0).data()).doesNotContainKey("backup");
    assertThat(d.resolve("out")).isDirectoryNotContaining("glob:**.bak*");
  }

  @Test
  void inPlaceReportsBackup(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    List<KnifeEvent> events = new ArrayList<>();

    BatchRewriter.run(new BatchRewriter.Target(List.of(f), null, true), SET_PATIENT_ID, events::add);

    assertThat(events.get(0).data()).containsEntry("backup", d.resolve("a.dcm.bak").toString());
  }

  @Test
  void stopSkipsRemainingFiles(@TempDir Path d) throws IOException {
    for (int i = 0; i < 10; i++) {
      TestDicom.ct().write(d.resolve(String.format("in/%02d.dcm", i)));
    }
    var stop = new io.dcmknife.core.event.StopSignal();
    List<KnifeEvent> events = new ArrayList<>();

    BatchSummary s = BatchRewriter.run(new BatchRewriter.Target(List.of(d.resolve("in")), d.resolve("out"), false),
        SET_PATIENT_ID, (dir, rel, result) -> dir.resolve(rel), e -> {
          events.add(e);
          if (events.stream().filter(x -> x.event().equals("file_done")).count() == 3) {
            stop.stop();
          }
        }, stop);

    assertThat(s.succeeded()).isEqualTo(3);
    try (var out = Files.list(d.resolve("out"))) {
      assertThat(out.count()).isEqualTo(3);
    }
    assertThat(events.getLast().event()).isEqualTo("progress");
  }

  /** 为目录建立另一个路径：先试符号链接，Windows 上无权限时改用目录联接（mklink /J，不需要管理员权限）。 */
  private static Path aliasOf(Path target, Path link) throws Exception {
    try {
      return Files.createSymbolicLink(link, target);
    } catch (IOException | UnsupportedOperationException e) {
      org.junit.jupiter.api.Assumptions.assumeTrue(
          System.getProperty("os.name").startsWith("Windows"), "无法创建符号链接");
      Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
          .redirectErrorStream(true).start();
      p.getInputStream().readAllBytes();
      org.junit.jupiter.api.Assumptions.assumeTrue(p.waitFor() == 0 && Files.isDirectory(link), "无法创建目录联接");
      return link;
    }
  }

  @Test
  void inPlaceKeepsNumberedBackups(@TempDir Path d) throws IOException {
    Path f = TestDicom.ct().patient("A", "P1").write(d.resolve("a.dcm"));
    var target = new BatchRewriter.Target(List.of(f), null, true);
    BatchRewriter.run(target, SET_PATIENT_ID, e -> {});
    assertThat(TestDicom.read(f).getString(Tag.PatientID)).isEqualTo("P2");
    assertThat(TestDicom.read(d.resolve("a.dcm.bak")).getString(Tag.PatientID)).isEqualTo("P1");
    BatchRewriter.run(target, SET_PATIENT_ID, e -> {});
    assertThat(d.resolve("a.dcm.bak.1")).exists();
    try (var files = Files.list(d)) {
      assertThat(files.map(p -> p.getFileName().toString())).containsExactlyInAnyOrder(
          "a.dcm", "a.dcm.bak", "a.dcm.bak.1");
    }
  }

  @Test
  void regeneratesFileMetaFromDatasetKeepingTransferSyntax(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    BatchRewriter.run(new BatchRewriter.Target(List.of(f), d.resolve("out"), false), ds -> {
      var copy = new Attributes(ds);
      copy.setString(Tag.SOPInstanceUID, VR.UI, "1.2.3.4");
      return copy;
    }, e -> {});
    Attributes fmi = TestDicom.readFmi(d.resolve("out/a.dcm"));
    assertThat(fmi.getString(Tag.MediaStorageSOPInstanceUID)).isEqualTo("1.2.3.4");
    assertThat(fmi.getString(Tag.TransferSyntaxUID)).isEqualTo(UID.ExplicitVRLittleEndian);
  }

  @Test
  void skipsNonDicomAndDicomdirAndRecordsFailures(@TempDir Path d) throws IOException {
    TestDicom.ct().write(d.resolve("in/a.dcm"));
    Files.writeString(d.resolve("in/readme.txt"), "hi");
    TestDicom.writeDicomdir(d.resolve("in/DICOMDIR"));
    List<KnifeEvent> events = new ArrayList<>();
    BatchSummary s = BatchRewriter.run(
        new BatchRewriter.Target(List.of(d.resolve("in")), d.resolve("out"), false), SET_PATIENT_ID,
        events::add);
    assertThat(s.total()).isEqualTo(3);
    assertThat(s.succeeded()).isEqualTo(1);
    assertThat(s.skipped()).isEqualTo(2);
    assertThat(s.failed()).isZero();
    assertThat(s.failures()).extracting(BatchSummary.FileFailure::code)
        .containsExactlyInAnyOrder("SKIPPED_DICOMDIR", "NOT_DICOM");
    assertThat(events).extracting(KnifeEvent::event).contains("file_skipped");
    assertThat(d.resolve("out/DICOMDIR")).doesNotExist();
  }

  @Test
  void transformFailureCountsAsFailed(@TempDir Path d) {
    Path f = TestDicom.ct().write(d.resolve("a.dcm"));
    BatchSummary s = BatchRewriter.run(new BatchRewriter.Target(List.of(f), d.resolve("out"), false),
        ds -> {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "坏值");
        }, e -> {});
    assertThat(s.failed()).isEqualTo(1);
    assertThat(s.failures()).singleElement().extracting(BatchSummary.FileFailure::code)
        .isEqualTo("INVALID_ARGUMENT");
    assertThat(d.resolve("out/a.dcm")).doesNotExist();
  }

  @Test
  void requiresExactlyOneOfOutputDirAndInPlace(@TempDir Path d) {
    assertThatThrownBy(() -> new BatchRewriter.Target(List.of(d), null, false))
        .isInstanceOf(KnifeException.class).extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
    assertThatThrownBy(() -> new BatchRewriter.Target(List.of(d), d.resolve("o"), true))
        .isInstanceOf(KnifeException.class).extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
  }

  @Test
  void outputInsideInputDirIsRejected(@TempDir Path d) {
    TestDicom.ct().write(d.resolve("in/a.dcm"));
    assertThatThrownBy(() -> BatchRewriter.run(
        new BatchRewriter.Target(List.of(d.resolve("in")), d.resolve("in/out"), false),
        SET_PATIENT_ID, e -> {}))
        .isInstanceOf(KnifeException.class).extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
  }

  /** 复制文件内容的 {@link BatchRewriter.FileStep}；各步可由测试覆盖。 */
  private static class CopyStep implements BatchRewriter.FileStep {
    @Override
    public Optional<KnifeError> skipReason(Path file, DicomFileInfo info) {
      return Optional.empty();
    }

    @Override
    public void write(Path file, OutputStream out) throws IOException {
      Files.copy(file, out);
    }

    @Override
    public void verify(Path file, Path written) throws IOException {
      assertThat(Files.mismatch(file, written)).isEqualTo(-1);
    }
  }

  private static BatchSummary runFiles(Path in, Path out, BatchRewriter.FileStep step, List<KnifeEvent> events) {
    return BatchRewriter.runFiles(new BatchRewriter.Target(List.of(in), out, false), step, events::add,
        StopSignal.NEVER);
  }

  @Test
  void runFilesKeepsRelativePathAndEmitsFileDone(@TempDir Path d) throws IOException {
    Path f = TestDicom.ct().write(d.resolve("in/p/a.dcm"));
    List<KnifeEvent> events = new ArrayList<>();

    BatchSummary s = runFiles(d.resolve("in"), d.resolve("out"), new CopyStep(), events);

    assertThat(s.succeeded()).isEqualTo(1);
    assertThat(Files.mismatch(f, d.resolve("out/p/a.dcm"))).isEqualTo(-1);
    assertThat(events).extracting(KnifeEvent::event).containsExactly("file_done", "progress");
    assertThat(events.getFirst().data()).doesNotContainKey("backup");
  }

  @Test
  void runFilesRecordsSkipReason(@TempDir Path d) {
    TestDicom.ct().write(d.resolve("in/a.dcm"));
    List<KnifeEvent> events = new ArrayList<>();

    BatchSummary s = runFiles(d.resolve("in"), d.resolve("out"), new CopyStep() {
      @Override
      public Optional<KnifeError> skipReason(Path file, DicomFileInfo info) {
        return Optional.of(ErrorCode.NO_PIXEL_DATA.toError(null));
      }
    }, events);

    assertThat(s.skipped()).isEqualTo(1);
    assertThat(s.failed()).isZero();
    assertThat(s.failures().getFirst().code()).isEqualTo("NO_PIXEL_DATA");
    assertThat(d.resolve("out")).doesNotExist();
    assertThat(events).extracting(KnifeEvent::event).containsExactly("file_skipped", "progress");
  }

  @Test
  void failedVerifyKeepsExistingOutputWithoutBackup(@TempDir Path d) throws IOException {
    TestDicom.ct().write(d.resolve("in/a.dcm"));
    Path existing = Files.writeString(Files.createDirectories(d.resolve("out")).resolve("a.dcm"), "old");

    BatchSummary s = runFiles(d.resolve("in"), d.resolve("out"), new CopyStep() {
      @Override
      public void verify(Path file, Path written) {
        throw new KnifeException(ErrorCode.IO_ERROR, "核对失败");
      }
    }, new ArrayList<>());

    assertThat(s.failed()).isEqualTo(1);
    assertThat(Files.readString(existing)).isEqualTo("old");
    try (var files = Files.list(d.resolve("out"))) {
      assertThat(files).containsExactly(existing);
    }
  }

  @Test
  void runFilesBacksUpExistingOutput(@TempDir Path d) throws IOException {
    Path f = TestDicom.ct().write(d.resolve("in/a.dcm"));
    Path existing = Files.writeString(Files.createDirectories(d.resolve("out")).resolve("a.dcm"), "old");
    List<KnifeEvent> events = new ArrayList<>();

    runFiles(d.resolve("in"), d.resolve("out"), new CopyStep(), events);

    assertThat(Files.mismatch(f, existing)).isEqualTo(-1);
    Path backup = d.resolve("out/a.dcm.bak");
    assertThat(Files.readString(backup)).isEqualTo("old");
    assertThat(events.getFirst().data()).containsEntry("backup", backup.toString());
  }

  @Test
  void runFilesStopsBetweenFiles(@TempDir Path d) {
    TestDicom.ct().write(d.resolve("in/a.dcm"));
    TestDicom.ct().write(d.resolve("in/b.dcm"));
    var stop = new StopSignal();

    BatchSummary s = BatchRewriter.runFiles(
        new BatchRewriter.Target(List.of(d.resolve("in")), d.resolve("out"), false), new CopyStep(),
        e -> stop.stop(), stop);

    assertThat(s.total()).isEqualTo(1);
  }

  @Test
  void linkageErrorFailsOnlyThatFile(@TempDir Path d) {
    TestDicom.ct().write(d.resolve("in/a.dcm"));
    TestDicom.ct().write(d.resolve("in/b.dcm"));

    BatchSummary s = runFiles(d.resolve("in"), d.resolve("out"), new CopyStep() {
      @Override
      public void write(Path file, OutputStream out) throws IOException {
        if (file.endsWith("a.dcm")) {
          throw new UnsatisfiedLinkError("no lib");
        }
        super.write(file, out);
      }
    }, new ArrayList<>());

    assertThat(s.failed()).isEqualTo(1);
    assertThat(s.succeeded()).isEqualTo(1);
  }
}
