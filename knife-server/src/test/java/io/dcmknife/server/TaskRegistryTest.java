package io.dcmknife.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TaskRegistryTest {
  private final TaskRegistry tasks = new TaskRegistry();

  @AfterEach
  void close() {
    tasks.close();
  }

  @Test
  void runsWorkAndCollectsSnapshot() throws Exception {
    TaskSnapshot started = tasks.start("edit", "修改", (events, stop) -> {
      for (int i = 0; i < 3; i++) {
        events.emit(KnifeEvent.of("file_done", Map.of("path", "f" + i, "output", "o" + i)));
      }
      events.emit(KnifeEvent.of("file_error", Map.of("path", "bad", "code", "IO_ERROR", "message", "x")));
      events.emit(KnifeEvent.of("progress", Map.of("done", 4, "total", 4, "failed", 1)));
      return "ok";
    });

    assertThat(started.state()).isIn("RUNNING", "SUCCEEDED");
    TaskSnapshot done = await(started.id());

    assertThat(done.state()).isEqualTo("SUCCEEDED");
    assertThat(done.kind()).isEqualTo("edit");
    assertThat(done.done()).isEqualTo(4);
    assertThat(done.total()).isEqualTo(4);
    assertThat(done.failed()).isEqualTo(1);
    assertThat(done.failures()).hasSize(1);
    assertThat(done.result()).isEqualTo("ok");
    assertThat(done.recent().getFirst()).containsEntry("path", "f2");
    assertThat(done.finishedAt()).isNotNull();
  }

  @Test
  void snapshotIsBoundedForLargeTasks() throws Exception {
    TaskSnapshot started = tasks.start("edit", "大批量", (events, stop) -> {
      for (int i = 0; i < 100_000; i++) {
        events.emit(KnifeEvent.of("file_done", Map.of("path", "f" + i, "output", "o")));
        events.emit(KnifeEvent.of("file_error", Map.of("path", "e" + i, "code", "IO_ERROR", "message", "x")));
      }
      return null;
    });

    TaskSnapshot done = await(started.id());

    assertThat(done.recent()).hasSize(200);
    assertThat(done.failures()).hasSize(1000);
    assertThat(done.done()).isEqualTo(200_000);
    assertThat(done.failed()).isEqualTo(100_000);
  }

  @Test
  void stopSetsStoppedState() throws Exception {
    var running = new CountDownLatch(1);
    TaskSnapshot started = tasks.start("store", "发送", (events, stop) -> {
      running.countDown();
      while (!stop.stopped()) {
        Thread.onSpinWait();
      }
      return "partial";
    });
    assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();

    tasks.stop(started.id());

    TaskSnapshot done = await(started.id());
    assertThat(done.state()).isEqualTo("STOPPED");
    assertThat(done.result()).isEqualTo("partial");
  }

  @Test
  void failureBecomesFailedWithError() throws Exception {
    TaskSnapshot started = tasks.start("store", "发送", (events, stop) -> {
      throw new KnifeException(ErrorCode.NODE_NOT_FOUND, "x");
    });

    TaskSnapshot done = await(started.id());

    assertThat(done.state()).isEqualTo("FAILED");
    assertThat(done.error().code()).isEqualTo("NODE_NOT_FOUND");
  }

  @Test
  void tasksAreIsolated() throws Exception {
    var gate = new CountDownLatch(1);
    TaskRegistry.Work work = (events, stop) -> {
      try {
        gate.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return null;
    };
    TaskSnapshot a = tasks.start("edit", "A", (events, stop) -> {
      events.emit(KnifeEvent.of("file_done", Map.of("path", "a", "output", "a")));
      return work.run(events, stop);
    });
    TaskSnapshot b = tasks.start("edit", "B", (events, stop) -> {
      events.emit(KnifeEvent.of("file_done", Map.of("path", "b", "output", "b")));
      return work.run(events, stop);
    });
    gate.countDown();

    assertThat(await(a.id()).recent()).extracting(m -> m.get("path")).containsExactly("a");
    assertThat(await(b.id()).recent()).extracting(m -> m.get("path")).containsExactly("b");
    assertThat(tasks.list()).extracting(TaskSnapshot::title).containsExactly("B", "A");
    assertThat(tasks.list()).allSatisfy(t -> assertThat(t.recent()).isEmpty());
  }

  @Test
  void unknownTaskIsNotFound() {
    assertThatThrownBy(() -> tasks.get("nope"))
        .isInstanceOfSatisfying(KnifeException.class,
            e -> assertThat(e.code()).isEqualTo(ErrorCode.TASK_NOT_FOUND));
  }

  private TaskSnapshot await(String id) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    TaskSnapshot s = tasks.get(id);
    while ("RUNNING".equals(s.state()) && System.nanoTime() < deadline) {
      Thread.sleep(10);
      s = tasks.get(id);
    }
    return s;
  }
}
