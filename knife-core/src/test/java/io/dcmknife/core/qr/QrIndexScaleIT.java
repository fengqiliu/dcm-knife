package io.dcmknife.core.qr;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.testing.TestDicom;
import java.nio.file.Path;
import java.time.Duration;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 规模验收：1,000 个检查 × 100 个实例。运行：{@code mvn -pl knife-core verify -Pscale -Dit.test=QrIndexScaleIT}，
 * 可用 {@code -Dscale.files=N} 调小。
 */
@org.junit.jupiter.api.Tag("scale")
class QrIndexScaleIT {
  static final int FILES = Integer.getInteger("scale.files", 100_000);
  static final int PER_STUDY = 100;

  @Test
  void hundredThousandFiles(@TempDir Path home) {
    Path root = home.resolve("received");
    long t0 = System.nanoTime();
    String study = null;
    for (int i = 0; i < FILES; i++) {
      if (i % PER_STUDY == 0) {
        study = TestDicom.newUid();
      }
      TestDicom.ct().patient("SCALE^" + (i / PER_STUDY), "S" + (i / PER_STUDY)).study(study)
          .set(org.dcm4che3.data.Tag.StudyDate, VR.DA, "2026" + String.format("%02d", 1 + i / PER_STUDY % 12) + "15")
          .write(root.resolve((i / PER_STUDY) + "/" + i + ".dcm"));
    }
    System.out.printf("生成 %d 个文件：%d 秒%n", FILES, Duration.ofNanos(System.nanoTime() - t0).toSeconds());

    try (var index = QrIndex.open(AppPaths.resolve(home, null).indexDb())) {
      IndexProgress first = index.sync(root, p -> { }, () -> false);
      System.out.printf("首次索引：%d ms，%s%n", first.elapsedMs(), first);
      assertThat(first.indexed()).isEqualTo(FILES);
      assertThat(Duration.ofMillis(first.elapsedMs())).isLessThan(Duration.ofMinutes(30));

      IndexProgress second = index.sync(root, p -> { }, () -> false);
      System.out.printf("再次索引：%d ms%n", second.elapsedMs());
      assertThat(second.unchanged()).isEqualTo(FILES);
      assertThat(second.elapsedMs()).isLessThan(Math.max(first.elapsedMs() / 5, 1_000));

      var keys = new Attributes();
      keys.setString(org.dcm4che3.data.Tag.QueryRetrieveLevel, VR.CS, "STUDY");
      keys.setString(org.dcm4che3.data.Tag.StudyDate, VR.DA, "20260301-20260331");
      keys.setNull(org.dcm4che3.data.Tag.StudyInstanceUID, VR.UI);
      long q0 = System.nanoTime();
      var rows = new QrQuery(index, root).find(QrModel.STUDY_ROOT, keys);
      long queryMs = Duration.ofNanos(System.nanoTime() - q0).toMillis();
      System.out.printf("STUDY 级查询：%d ms，%d 条%n", queryMs, rows.size());
      assertThat(rows).hasSize(FILES / PER_STUDY / 12 + (FILES / PER_STUDY % 12 >= 3 ? 1 : 0));
      assertThat(queryMs).isLessThan(2_000);
    } catch (org.dcm4che3.net.service.DicomServiceException e) {
      throw new AssertionError(e);
    }
  }
}
