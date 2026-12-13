package io.dcmknife.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.mwl.TestMppsScu;
import io.dcmknife.core.mwl.WorklistSource;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scp.ScpBase;
import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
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

  @Test
  void storeStartWithCommitOptions() throws Exception {
    var paths = AppPaths.resolve(home, null);
    try (var api = new ScpApi(paths, new DiagnosisStore(paths), new FileScope(paths, false, null))) {
      var commit = new ScpApi.Commit(true, "new", "CT01@127.0.0.1:11112", null, List.of("1.2.3"), 3, "0x0110", 2);
      ScpApi.Snapshot s = api.storage.start(new ScpApi.Options("STORESCP", 0, paths.received().toString(), commit,
          null));

      assertThat(s.running()).isTrue();
      assertThat(s.events()).anySatisfy(e -> {
        assertThat(e.event()).isEqualTo("scp_started");
        assertThat(e.data()).containsEntry("commit", true);
      });
      assertThat(s.summary().commitRequests()).isZero();
      api.storage.stop();

      var off = api.storage.start(new ScpApi.Options("STORESCP", 0, paths.received().toString(),
          new ScpApi.Commit(false, null, null, null, null, null, null, null), null));
      assertThat(off.events()).anySatisfy(e -> assertThat(e.data()).doesNotContainKey("commit"));
      api.storage.stop();
    }
  }

  @Test
  void optionsJsonCarriesCommitAndMpps() throws Exception {
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    var o = json.readValue("{\"aet\":\"A\",\"port\":0,\"path\":\"p\",\"commit\":{\"enabled\":true,"
        + "\"reply\":\"new\",\"failUids\":[\"1.2\"],\"delaySeconds\":3},\"mpps\":false}", ScpApi.Options.class);
    assertThat(o.commit().reply()).isEqualTo("new");
    assertThat(o.commit().failUids()).containsExactly("1.2");
    assertThat(o.mpps()).isFalse();
    assertThat(ScpApi.commitOptions(o.commit()).delay()).isEqualTo(Duration.ofSeconds(3));
    var plain = json.readValue("{\"aet\":\"A\",\"port\":0,\"path\":\"p\"}", ScpApi.Options.class);
    assertThat(plain.commit()).isNull();
    assertThat(ScpApi.commitOptions(plain.commit()).enabled()).isTrue();
  }

  @Test
  void invalidCommitOptionsAreRejected() throws Exception {
    var paths = AppPaths.resolve(home, null);
    try (var api = new ScpApi(paths, new DiagnosisStore(paths), new FileScope(paths, false, null))) {
      for (var bad : List.of(
          new ScpApi.Commit(true, "bogus", null, null, null, null, null, null),
          new ScpApi.Commit(true, null, "AE@host", null, null, null, null, null),
          new ScpApi.Commit(true, null, null, 0, null, null, null, null),
          new ScpApi.Commit(true, null, null, null, null, 0, null, null),
          new ScpApi.Commit(true, null, null, null, null, null, "xyz", null),
          new ScpApi.Commit(true, null, null, null, null, null, null, -1),
          new ScpApi.Commit(true, null, null, null, null, null, null, 301))) {
        assertThatThrownBy(() -> api.storage.start(new ScpApi.Options("STORESCP", 0, paths.received().toString(),
            bad, null))).as(bad.toString()).isInstanceOf(KnifeException.class)
            .hasMessageContaining("INVALID_ARGUMENT");
      }
      assertThat(api.storage.snapshot().running()).isFalse();
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void mwlSnapshotCarriesMppsEvents() throws Exception {
    var paths = AppPaths.resolve(home, null);
    Path data = paths.mwl().resolve("worklist.json");
    WorklistSource.writeSample(data);
    try (var api = new ScpApi(paths, new DiagnosisStore(paths), new FileScope(paths, false, null))) {
      ScpApi.Snapshot s = api.mwl.start(new ScpApi.Options("MWLSCP", 0, data.toString(), null, true));
      assertThat(s.events()).anySatisfy(e -> assertThat(e.data()).containsEntry("mpps", true));
      String iuid = TestDicom.newUid();
      try (var scu = new TestMppsScu(s.summary().port(), "MWLSCP")) {
        assertThat(scu.create(iuid, mpps()).status()).isZero();
      }

      ScpApi.Snapshot after = api.mwl.snapshot();
      assertThat(after.events()).anySatisfy(e -> {
        assertThat(e.event()).isEqualTo("mpps_received");
        assertThat(e.detail()).contains("CT01");
        assertThat((Map<String, Object>) e.data().get("worklistMatch")).containsEntry("matched", true);
      });
      assertThat(after.summary().mppsCreated()).isEqualTo(1);
      assertThat(paths.data().resolve("mpps/" + iuid + ".dcm")).isRegularFile();
      api.mwl.stop();

      var off = api.mwl.start(new ScpApi.Options("MWLSCP", 0, data.toString(), null, false));
      assertThat(off.events()).anySatisfy(e -> assertThat(e.data()).doesNotContainKey("mpps"));
    }
  }

  private static Attributes mpps() {
    Attributes a = new Attributes();
    a.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    a.setString(Tag.PatientName, VR.PN, "张三");
    a.setString(Tag.PatientID, VR.LO, "P0001");
    a.setString(Tag.PerformedProcedureStepID, VR.SH, "PPS1");
    a.setString(Tag.PerformedStationAETitle, VR.AE, "CT01");
    a.setString(Tag.PerformedProcedureStepStartDate, VR.DA, "20261213");
    a.setString(Tag.PerformedProcedureStepStartTime, VR.TM, "090000");
    a.setString(Tag.PerformedProcedureStepStatus, VR.CS, "IN PROGRESS");
    a.setString(Tag.Modality, VR.CS, "CT");
    Attributes item = new Attributes();
    item.setString(Tag.AccessionNumber, VR.SH, "ACC0001");
    item.setString(Tag.StudyInstanceUID, VR.UI, TestDicom.newUid());
    a.newSequence(Tag.ScheduledStepAttributesSequence, 1).add(item);
    return a;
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

  /** 停止要等后台工作（最长 --commit-delay 加 15 秒）：期间界面轮询的快照不能被卡住。 */
  @Test
  void snapshotDoesNotWaitForDrainingStop() throws Exception {
    var paths = AppPaths.resolve(home, null);
    Files.createDirectories(paths.received());
    var stopping = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var api = new ScpApi(paths, new DiagnosisStore(paths), new FileScope(paths, false, null))) {
      api.qrFactory = (opts, index, destinations, events, reports) ->
          new ScpBase("test-qr", opts.aet(), opts.bindHost(), opts.port(), Set.of(), events, reports) {
            @Override
            protected Map<String, Object> startedData() {
              return Map.of();
            }

            @Override
            public void start() {}

            @Override
            public void stop() {
              stopping.countDown();
              try {
                release.await(20, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
          };
      api.qr.start(new ScpApi.Options("QRSCP", 0, paths.received().toString()));
      var stop = CompletableFuture.supplyAsync(api.qr::stop);
      assertThat(stopping.await(5, TimeUnit.SECONDS)).isTrue();

      var snapshot = CompletableFuture.supplyAsync(api.qr::snapshot);
      try {
        assertThat(snapshot.get(2, TimeUnit.SECONDS).running()).as("停止进行中仍显示运行").isTrue();
      } finally {
        release.countDown();
      }
      assertThat(stop.get(10, TimeUnit.SECONDS).running()).isFalse();
      assertThat(api.qr.snapshot().running()).isFalse();
    }
  }
}
