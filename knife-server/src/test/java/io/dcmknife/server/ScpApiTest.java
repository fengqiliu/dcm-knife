package io.dcmknife.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.scp.ScpBase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class ScpApiTest {
  @TempDir Path home;

  /** 后台启动抛出 Error（如内存不足、sqlite 本地库链接失败）时，界面状态要回到未运行并显示错误。 */
  @Test
  void qrStartErrorIsReportedAndServiceMarkedStopped() throws Exception {
    var paths = AppPaths.resolve(home, null);
    Files.createDirectories(paths.received());
    try (var api = new ScpApi(paths, new DiagnosisStore(paths), new FileScope(paths, false, null))) {
      api.qrFactory = (opts, index, destinations, events, reports) ->
          new ScpBase("test-qr", opts.aet(), opts.bindHost(), opts.port(), Set.of(), events, reports) {
            @Override
            protected Map<String, Object> startedData() {
              return Map.of();
            }

            @Override
            public void start() {
              throw new OutOfMemoryError("模拟内存不足");
            }
          };

      api.qr.start(new ScpApi.Options("QRSCP", 0, paths.received().toString()));

      long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      ScpApi.Snapshot state = api.qr.snapshot();
      while (state.running() && System.nanoTime() < deadline) {
        Thread.sleep(20);
        state = api.qr.snapshot();
      }
      assertThat(state.running()).as("启动失败后应标记为未运行").isFalse();
      assertThat(state.error()).contains("模拟内存不足");
      assertThat(state.events()).anySatisfy(e -> assertThat(e.event()).isEqualTo("error"));
    }
  }
}
