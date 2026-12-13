package io.dcmknife.core.stgcmt;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.qr.QrIndex;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.dcm4che3.data.UID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 规模验收：一次承诺请求带 100,000 个实例，按索引逐个查找并回报。索引记录直接写入（不真发图）：前 1,000 条的文件
 * 存在，其余文件不存在，回失败，事件中的失败列表封顶 1,000 条。运行：
 * {@code mvn -pl knife-core -am verify -Pscale -Dit.test=CommitScaleIT}，可用 {@code -Dscale.commit=N} 调小。
 */
@Tag("scale")
class CommitScaleIT {
  static final int COUNT = Integer.getInteger("scale.commit", 100_000);
  static final int PRESENT = Math.min(1_000, COUNT);

  @Test
  void hundredThousandInstancesInOneRequest(@TempDir Path home) throws Exception {
    AppPaths paths = AppPaths.resolve(home, null);
    Path recv = Files.createDirectories(home.resolve("received"));
    String root = recv.toRealPath().toString() + File.separator;
    List<CommitItem> items = new ArrayList<>(COUNT);
    long t0 = System.nanoTime();
    try (QrIndex index = QrIndex.open(paths.indexDb())) {
      try (var c = DriverManager.getConnection("jdbc:sqlite:" + paths.indexDb().toAbsolutePath());
          var st = c.prepareStatement("INSERT INTO instance(path, size, mtime, patient_id, study_iuid, series_iuid,"
              + " sop_iuid, sop_cuid, ts, modality, header) VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
        c.setAutoCommit(false);
        String study = TestDicom.newUid();
        String series = TestDicom.newUid();
        for (int i = 0; i < COUNT; i++) {
          String iuid = TestDicom.newUid();
          String path = root + "s" + (i / 1000) + File.separator + i + ".dcm";
          if (i < PRESENT) {
            Path f = Path.of(path);
            Files.createDirectories(f.getParent());
            Files.writeString(f, "x");
          }
          st.setString(1, path);
          st.setLong(2, 1);
          st.setLong(3, 0);
          st.setString(4, "SCALE");
          st.setString(5, study);
          st.setString(6, series);
          st.setString(7, iuid);
          st.setString(8, UID.CTImageStorage);
          st.setString(9, UID.ExplicitVRLittleEndian);
          st.setString(10, "CT");
          st.setBytes(11, new byte[0]);
          st.addBatch();
          if (i % 5_000 == 4_999) {
            st.executeBatch();
          }
          items.add(new CommitItem(UID.CTImageStorage, iuid));
        }
        st.executeBatch();
        c.commit();
      }
      System.out.printf("写入 %d 条索引记录：%d 秒%n", COUNT, Duration.ofNanos(System.nanoTime() - t0).toSeconds());

      List<KnifeEvent> events = new CopyOnWriteArrayList<>();
      var opts = new StorageScpOptions("STORESCP", "127.0.0.1", TestScp.freePort(), recv, Set.of(), Set.of(),
          Set.of(), null, CommitOptions.DEFAULT);
      var scp = new StorageScp(opts, events::add, new DiagnosisStore(paths), index, null);
      scp.start();
      try (var scu = new TestCommitScu("MODALITY")) {
        long r0 = System.nanoTime();
        assertThat(scu.request(scp.port(), "STORESCP", TestDicom.newUid(), items, 120_000)).isZero();
        var report = scu.awaitReport(1_000);
        long ms = Duration.ofNanos(System.nanoTime() - r0).toMillis();
        System.out.printf("承诺 %d 个实例：请求到收到回报 %d ms%n", COUNT, ms);

        assertThat(report).isNotNull();
        assertThat(report.succeeded()).isEqualTo(PRESENT);
        assertThat(report.failed()).isEqualTo(COUNT - PRESENT);
        assertThat(ms).isLessThan(60_000);
        var commitReport = events.stream().filter(e -> e.event().equals("commit_report")).findFirst().orElseThrow();
        assertThat(commitReport.data()).containsEntry("succeeded", PRESENT)
            .containsEntry("failed", COUNT - PRESENT)
            .containsEntry("failuresTruncated", COUNT - PRESENT > CommitEvaluator.MAX_FAILURES);
        assertThat((List<?>) commitReport.data().get("failures"))
            .hasSize(Math.min(COUNT - PRESENT, CommitEvaluator.MAX_FAILURES));
      } finally {
        scp.stop();
      }
    }
  }
}
