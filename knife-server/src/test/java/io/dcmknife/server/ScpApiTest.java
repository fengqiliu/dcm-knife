package io.dcmknife.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.scp.ScpBase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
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

  /** 某个监听器停止失败时，其余监听器仍要关闭；第一个异常抛出，其余附在 suppressed 中。 */
  @Test
  void closeStopsEveryListenerEvenWhenOneFails() throws Exception {
    var paths = AppPaths.resolve(home, null);
    var api = new ScpApi(paths, new DiagnosisStore(paths), new FileScope(paths, false, null));
    var qrStopped = new AtomicBoolean();
    attach(api.storage, fake(() -> {
      throw new IllegalStateException("storage 停止失败");
    }));
    attach(api.mwl, fake(() -> {
      throw new IllegalStateException("mwl 停止失败");
    }));
    attach(api.qr, fake(() -> qrStopped.set(true)));

    assertThatThrownBy(api::close)
        .hasMessage("storage 停止失败")
        .satisfies(e -> assertThat(e.getSuppressed()).extracting(Throwable::getMessage)
            .containsExactly("mwl 停止失败"));
    assertThat(qrStopped).isTrue();
    assertThat(api.qr.snapshot().running()).isFalse();
  }

  private static ScpBase fake(Runnable onStop) {
    return new ScpBase("test-fake", "FAKE", "127.0.0.1", 0, Set.of(), e -> { }, null) {
      @Override
      protected Map<String, Object> startedData() {
        return Map.of();
      }

      @Override
      public void stop() {
        onStop.run();
      }
    };
  }

  /** 把监听器置为运行状态（只在测试中直接设置）。 */
  private static void attach(ScpApi.Listener listener, ScpBase service) throws Exception {
    var active = ScpApi.Listener.class.getDeclaredField("active");
    active.setAccessible(true);
    active.set(listener, service);
  }
}
