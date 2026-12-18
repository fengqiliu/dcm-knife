package io.dcmknife.core.qr;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QrIndexTest {
  @TempDir Path home;
  Path root;
  QrIndex index;

  @BeforeEach
  void open() throws Exception {
    root = Files.createDirectories(home.resolve("received"));
    index = QrIndex.open(AppPaths.resolve(home, null).indexDb());
  }

  @AfterEach
  void close() {
    index.close();
  }

  @Test
  void indexDbLivesUnderData() {
    assertThat(AppPaths.resolve(home, null).indexDb()).endsWith(Path.of("data", "index.db"));
  }

  @Test
  void firstSyncIndexesAllDicomAndSkipsOthers() throws Exception {
    for (int i = 0; i < 3; i++) {
      TestDicom.ct().write(root.resolve("p/" + i + ".dcm"));
    }
    Files.writeString(root.resolve("notes.txt"), "not dicom");
    Files.createFile(root.resolve("empty.dcm"));
    Files.writeString(root.resolve("x.dcm.part"), "partial");

    IndexProgress result = index.sync(root, p -> {}, () -> false);

    assertThat(result.indexed()).isEqualTo(3);
    assertThat(result.failed()).isEqualTo(2);
    assertThat(result.scanned()).isEqualTo(5);
    assertThat(result.done()).isTrue();
    assertThat(index.count(root)).isEqualTo(3);
  }

  @Test
  void directoryVanishingDuringWalkIsSkipped() throws Exception {
    // 目录的遍历顺序由文件系统决定（ext4 不按名称）：a、b 各放满一批，第一批提交时必有一个尚未进入
    Path a = root.resolve("a");
    Path b = root.resolve("b");
    for (int i = 0; i < QrIndex.BATCH; i++) {
      TestDicom.ct().write(a.resolve(i + ".dcm"));
      TestDicom.ct().write(b.resolve(i + ".dcm"));
    }
    TestDicom.ct().write(root.resolve("c/y.dcm"));

    IndexProgress result = index.sync(root, p -> {
      if (!p.done() && Files.exists(a) && Files.exists(b)) {
        deleteTree(index.count(a) == 0 ? a : b); // 删除索引中还没有记录的那个，即尚未进入的目录
      }
    }, () -> false);

    assertThat(result.done()).isTrue();
    assertThat(result.indexed()).isEqualTo(QrIndex.BATCH + 1);
    assertThat(result.failed()).isLessThanOrEqualTo(1); // 目录项可能已在列表中，访问失败时计 1
  }

  private static void deleteTree(Path dir) {
    try (var s = Files.walk(dir)) {
      for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.delete(p);
      }
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @Test
  void secondSyncOnlyReparsesChanged() throws Exception {
    List<Path> files = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      files.add(TestDicom.ct().write(root.resolve(i + ".dcm")));
    }
    index.sync(root, p -> {}, () -> false);

    IndexProgress again = index.sync(root, p -> {}, () -> false);
    assertThat(again.unchanged()).isEqualTo(3);
    assertThat(again.indexed()).isZero();

    TestDicom.ct().set(Tag.StudyDescription, VR.LO, "changed and longer").write(files.get(0));
    Files.delete(files.get(1));
    IndexProgress changed = index.sync(root, p -> {}, () -> false);
    assertThat(changed.indexed()).isEqualTo(1);
    assertThat(changed.unchanged()).isEqualTo(1);
    assertThat(changed.removed()).isEqualTo(1);
    assertThat(index.count(root)).isEqualTo(2);
  }

  @Test
  void changedFileThatNoLongerParsesIsRemoved() throws Exception {
    Path broken = TestDicom.ct().write(root.resolve("a.dcm"));
    TestDicom.ct().write(root.resolve("b.dcm"));
    index.sync(root, p -> {}, () -> false);
    assertThat(index.count(root)).isEqualTo(2);

    Files.writeString(broken, "rewritten, no longer dicom");
    IndexProgress result = index.sync(root, p -> {}, () -> false);

    assertThat(result.failed()).isOne();
    assertThat(result.unchanged()).isOne();
    assertThat(index.count(root)).isOne();
  }

  @Test
  void putOfFileThatNoLongerParsesRemovesTheRow() throws Exception {
    Path file = TestDicom.ct().write(root.resolve("one.dcm"));
    index.put(root, file);
    assertThat(index.count(root)).isOne();

    Files.writeString(file, "rewritten, no longer dicom");
    index.put(root, file);

    assertThat(index.count(root)).isZero();
  }

  @Test
  void indexOwnFilesAreSkippedWhenUnderTheRoot() throws Exception {
    TestDicom.ct().write(root.resolve("a.dcm"));
    TestDicom.ct().write(root.resolve("b.dcm"));
    index.put(root, TestDicom.ct().write(root.resolve("c.dcm"))); // 让 WAL 中有内容
    assertThat(Path.of(index.file() + "-wal")).exists();

    IndexProgress result = index.sync(home, p -> {}, () -> false);

    assertThat(result.failed()).isZero();
    assertThat(result.scanned()).isEqualTo(3);
    assertThat(index.count(home)).isEqualTo(3);
  }

  /** 文件头声明了远超文件大小的元素长度：按文件大小限制读取，计为失败，不按声明长度分配内存。 */
  @Test
  void corruptElementLengthIsBoundedByFileSize() throws Exception {
    Path corrupt = root.resolve("corrupt.dcm");
    var ds = new Attributes();
    ds.setString(Tag.SOPClassUID, VR.UI, "1.2.840.10008.5.1.4.1.1.2");
    ds.setString(Tag.SOPInstanceUID, VR.UI, TestDicom.newUid());
    try (var out = new org.dcm4che3.io.DicomOutputStream(corrupt.toFile())) {
      out.writeDataset(ds.createFileMetaInformation(org.dcm4che3.data.UID.ImplicitVRLittleEndian), ds);
    }
    // 隐式小端：(0010,0010) PatientName，长度 0x7FFFFFF0，后面只有几个字节
    Files.write(corrupt, new byte[] {0x10, 0x00, 0x10, 0x00, (byte) 0xF0, (byte) 0xFF, (byte) 0xFF, 0x7F,
        'A', 'B', 'C', 'D'}, java.nio.file.StandardOpenOption.APPEND);
    var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();

    long before = threads.getCurrentThreadAllocatedBytes();
    IndexProgress result = index.sync(root, p -> {}, () -> false);
    long allocated = threads.getCurrentThreadAllocatedBytes() - before;

    assertThat(result.failed()).isOne();
    assertThat(index.count(root)).isZero();
    assertThat(allocated).as("同步时分配的字节数").isLessThan(16L << 20);
  }

  @Test
  void headerExcludesPixelData() {
    Path file = TestDicom.ct().patient("WANG^WU", "P9").write(root.resolve("a.dcm"));
    index.sync(root, p -> {}, () -> false);

    Attributes header = index.read(c -> {
      try (var st = c.prepareStatement("SELECT header FROM instance WHERE path = ?")) {
        st.setString(1, file.toRealPath().toString());
        try (var rs = st.executeQuery()) {
          rs.next();
          return QrIndex.decode(rs.getBytes(1));
        }
      }
    });
    assertThat(header.contains(Tag.PixelData)).isFalse();
    assertThat(header.getString(Tag.PatientName)).isEqualTo("WANG^WU");
  }

  @Test
  void concurrentPutDuringSync() throws Exception {
    for (int i = 0; i < 3; i++) {
      TestDicom.ct().write(root.resolve("base" + i + ".dcm"));
    }
    var puts = CompletableFuture.runAsync(() -> {
      for (int i = 0; i < 20; i++) {
        index.put(root, TestDicom.ct().write(root.resolve("new/" + i + ".dcm")));
      }
    });
    index.sync(root, p -> {}, () -> false);
    puts.get();

    assertThat(index.count(root)).isEqualTo(23);
  }

  @Test
  void putIsVisibleWithoutSync() {
    index.put(root, TestDicom.ct().write(root.resolve("one.dcm")));
    assertThat(index.count(root)).isEqualTo(1);
  }

  @Test
  void progressReportedPerBatch() {
    for (int i = 0; i < 1_200; i++) {
      TestDicom.ct().write(root.resolve("s/" + i + ".dcm"));
    }
    List<IndexProgress> seen = new ArrayList<>();

    index.sync(root, seen::add, () -> false);

    assertThat(seen).hasSizeGreaterThanOrEqualTo(3);
    assertThat(seen.getLast().done()).isTrue();
    assertThat(seen.getLast().indexed()).isEqualTo(1_200);
  }

  @Test
  void syncDefersCheckpointsUntilTheEndAndTruncatesTheWal() throws Exception {
    for (int i = 0; i < 1_200; i++) {
      TestDicom.ct().write(root.resolve(i + ".dcm"));
    }
    var duringSync = new ArrayList<Integer>();
    index.sync(root, p -> {
      if (!p.done()) {
        duringSync.add(autoCheckpoint());
      }
    }, () -> false);

    assertThat(duringSync).hasSize(2).containsOnly(0);
    assertThat(autoCheckpoint()).isEqualTo(10_000);
    assertThat(Files.size(Path.of(index.file() + "-wal"))).isZero();
  }

  @Test
  void cancelledSyncAlsoRestoresCheckpointing() throws Exception {
    for (int i = 0; i < 3; i++) {
      TestDicom.ct().write(root.resolve(i + ".dcm"));
    }
    var checks = new AtomicInteger();
    var partial = index.sync(root, p -> {}, () -> checks.incrementAndGet() > 2);

    assertThat(partial.done()).isFalse();
    assertThat(autoCheckpoint()).isEqualTo(10_000);
    assertThat(Files.size(Path.of(index.file() + "-wal"))).isZero();
  }

  /** 逐个收图时，WAL 超过 SQLite 默认的 1000 页也不写回主库：频繁检查点在机械硬盘上会拖慢每次接收。 */
  @Test
  void putsBeyondTheDefaultThresholdDoNotCheckpoint() throws Exception {
    index.sync(root, p -> {}, () -> false); // 先截断 WAL，主库大小从此固定
    long before = Files.size(index.file());
    for (int i = 0; i < 400; i++) {
      index.put(root, TestDicom.ct().write(root.resolve(i + ".dcm")));
    }

    assertThat(Files.size(Path.of(index.file() + "-wal"))).as("WAL 字节数").isGreaterThan(1_000 * 4_096 * 3 / 2);
    assertThat(Files.size(index.file())).as("主库字节数").isEqualTo(before);
    assertThat(index.count(root)).isEqualTo(400);

    index.close();
    assertThat(Path.of(index.file() + "-wal")).doesNotExist();
    index = QrIndex.open(index.file());
    assertThat(index.count(root)).isEqualTo(400);
  }

  private int autoCheckpoint() {
    return index.read(c -> {
      try (var st = c.createStatement(); var rs = st.executeQuery("PRAGMA wal_autocheckpoint")) {
        rs.next();
        return rs.getInt(1);
      }
    });
  }

  @Test
  void cancelCommitsPartialBatchWithoutPruningUnvisitedFiles() throws Exception {
    Path original = TestDicom.ct().write(root.resolve("old.dcm"));
    index.sync(root, p -> {}, () -> false);
    Files.delete(original);
    for (int i = 0; i < 4; i++) {
      TestDicom.ct().write(root.resolve("test-" + i + ".dcm"));
    }
    var checks = new AtomicInteger();
    var partial = index.sync(root, p -> {}, () -> checks.incrementAndGet() > 2);
    assertThat(partial.done()).isFalse();
    assertThat(partial.indexed()).isEqualTo(2);
    assertThat(index.count(root)).isEqualTo(3);
    var resumed = index.sync(root, p -> {}, () -> false);
    assertThat(resumed.unchanged()).isEqualTo(2);
    assertThat(resumed.indexed()).isEqualTo(2);
    assertThat(resumed.removed()).isOne();
    assertThat(index.count(root)).isEqualTo(4);
  }

  @Test
  void cancelStopsBetweenBatches() {
    for (int i = 0; i < 1_200; i++) {
      TestDicom.ct().write(root.resolve("s/" + i + ".dcm"));
    }
    var batches = new AtomicInteger();

    IndexProgress result = index.sync(root, p -> batches.incrementAndGet(), () -> batches.get() >= 1);

    assertThat(result.done()).isFalse();
    assertThat(index.count(root)).isEqualTo(500);
  }
}
