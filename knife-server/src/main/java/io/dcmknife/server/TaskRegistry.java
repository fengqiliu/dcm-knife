package io.dcmknife.server;

import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.mpps.MppsClient;
import io.dcmknife.core.stgcmt.CommitClient;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 在后台线程运行界面任务，把事件折叠成大小固定的快照。只保存在本次界面运行期间。 */
final class TaskRegistry implements AutoCloseable {
  static final int RECENT = 200;
  static final int FAILURES = 1000;
  static final int ASSOCIATIONS = 50;
  static final int FINISHED_KEPT = 50;
  private static final Set<String> FILE_EVENTS = Set.of("file_result", "file_done", "file_error", "file_skipped");
  private static final Set<String> OK_RESULTS = Set.of("SUCCESS", "WARNING");

  /** 任务内容：通过 {@code events} 报告进度，在文件之间检查 {@code stop}。 */
  @FunctionalInterface
  interface Work {
    Object run(EventSink events, StopSignal stop);
  }

  /** 失败时仍需向界面保留逐项结果和诊断。 */
  record FailedResult(Object result, KnifeError error) {}

  private final Map<String, Task> tasks = new LinkedHashMap<>();

  TaskSnapshot start(String kind, String title, Work work) {
    return start(kind, title, null, work);
  }

  /** {@code lock} 非空时，同一时刻只允许一个持有该值的任务运行，否则报 {@code JOB_BUSY}。 */
  TaskSnapshot start(String kind, String title, String lock, Work work) {
    var task = new Task(UUID.randomUUID().toString(), kind, title, lock);
    synchronized (tasks) {
      if (lock != null && tasks.values().stream().anyMatch(t -> lock.equals(t.lock) && !t.finished())) {
        throw new KnifeException(ErrorCode.JOB_BUSY, lock);
      }
      tasks.put(task.id, task);
      prune();
    }
    task.thread = Thread.ofVirtual().name("dcmknife-task-" + kind).start(() -> task.run(work));
    return task.snapshot(true);
  }

  TaskSnapshot get(String id) {
    return find(id).snapshot(true);
  }

  TaskSnapshot retry(String id, java.util.function.Function<RetrieveProgress.View, TaskSnapshot> submit) {
    Task previous = find(id);
    // 不持有任务表锁运行校验或启动新任务，串行化同一历史任务的重试。
    synchronized (previous.retryLock) {
      var view = previous.snapshot(true).transfer();
      if (!previous.finished() || view == null || view.retryRows().isEmpty() || view.retryTaskId() != null) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "任务未结束、已提交重试或没有待重试记录");
      }
      var next = submit.apply(view);
      synchronized (previous) {
        previous.transfer.retryTaskId = next.id();
      }
      return next;
    }
  }

  List<TaskSnapshot> list() {
    List<Task> all;
    synchronized (tasks) {
      all = new ArrayList<>(tasks.values());
    }
    List<TaskSnapshot> result = new ArrayList<>(all.size());
    for (int i = all.size() - 1; i >= 0; i--) {
      result.add(all.get(i).snapshot(false));
    }
    return result;
  }

  /** 尚未结束的任务标题，供关闭窗口前提示。 */
  List<String> running() {
    synchronized (tasks) {
      return tasks.values().stream().filter(t -> !t.finished()).map(t -> t.title).toList();
    }
  }

  TaskSnapshot stop(String id) {
    Task task = find(id);
    task.stop.stop();
    return task.snapshot(true);
  }

  @Override
  public void close() {
    List<Task> all;
    synchronized (tasks) {
      all = new ArrayList<>(tasks.values());
    }
    all.forEach(t -> t.stop.stop());
    long deadline = System.nanoTime() + 5_000_000_000L;
    for (Task t : all) {
      long left = deadline - System.nanoTime();
      if (t.thread != null && left > 0) {
        try {
          t.thread.join(java.time.Duration.ofNanos(left));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  private Task find(String id) {
    synchronized (tasks) {
      Task task = tasks.get(id);
      if (task == null) {
        throw new KnifeException(ErrorCode.TASK_NOT_FOUND, id);
      }
      return task;
    }
  }

  /** 只保留最近 {@link #FINISHED_KEPT} 个已结束的任务；运行中的任务不删。 */
  private void prune() {
    long finished = tasks.values().stream().filter(t -> t.finished()).count();
    var it = tasks.values().iterator();
    while (finished > FINISHED_KEPT && it.hasNext()) {
      if (it.next().finished()) {
        it.remove();
        finished--;
      }
    }
  }

  private static final class Task implements EventSink {
    final String id;
    final String kind;
    final String title;
    final String lock;
    final Instant startedAt = Instant.now();
    final StopSignal stop = new StopSignal();
    final Object retryLock = new Object();
    final RetrieveProgress transfer;
    volatile Thread thread;
    private String state = "RUNNING";
    private Instant finishedAt;
    private int counted;
    private int countedFailed;
    private int progressDone;
    private int progressFailed;
    private int total;
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final List<Map<String, Object>> failures = new ArrayList<>();
    private final Deque<Object> associations = new ArrayDeque<>();
    private Object result;
    private KnifeError error;

    Task(String id, String kind, String title, String lock) {
      this.lock = lock;
      this.id = id;
      this.kind = kind;
      transfer = kind.equals("get") || kind.equals("move") ? new RetrieveProgress() : null;
      this.title = title;
    }

    void run(Work work) {
      try {
        Object value = work.run(this, stop);
        if (value instanceof FailedResult failed) {
          finish("FAILED", failed.result(), failed.error());
        } else {
          boolean stopped = stop.stopped()
              && !(value instanceof CommitClient.Result || value instanceof MppsClient.Result)
              && (transfer == null || progressDone < total
              || transfer.hasUnfinished());
          finish(stopped ? "STOPPED" : "SUCCEEDED", value, null);
        }
      } catch (KnifeException e) {
        finish("FAILED", null, e.toError());
      } catch (RuntimeException | Error e) {
        finish("FAILED", null, ErrorCode.INTERNAL_ERROR.toError(String.valueOf(e)));
      }
    }

    synchronized void finish(String state, Object result, KnifeError error) {
      if (error != null && ErrorCode.STOPPED.name().equals(error.code())) state = "STOPPED";
      if (result instanceof CommitClient.Result commit) {
        total = commit.requested();
        if (commit.report() != null) {
          progressDone = total;
          progressFailed = commit.report().failed();
        }
      }
      this.state = state;
      this.result = result;
      this.error = error;
      this.finishedAt = Instant.now();
      if (transfer != null) transfer.finish();
    }

    synchronized boolean finished() {
      return finishedAt != null;
    }

    @Override
    public synchronized void emit(KnifeEvent e) {
      if (finished()) return;
      if (transfer != null) transfer.accept(e);
      Map<String, Object> data = e.data();
      switch (e.event()) {
        case "commit_accepted" -> {
          var accepted = (CommitClient.Result) data.get("result");
          result = accepted;
          total = accepted.requested();
        }
        case "progress" -> {
          progressDone = Math.max(progressDone, intOf(data.get("done")));
          progressFailed = Math.max(progressFailed, intOf(data.get("failed")));
          total = Math.max(total, intOf(data.get("total")));
        }
        case "store_failed" -> {
          if (failures.size() < FAILURES) failures.add(new LinkedHashMap<>(data));
        }
        case "file_stored" -> {
          recent.addFirst(new LinkedHashMap<>(data));
          if (recent.size() > RECENT) recent.removeLast();
        }
        case "association" -> {
          associations.addFirst(data.get("report"));
          if (associations.size() > ASSOCIATIONS) {
            associations.removeLast();
          }
        }
        default -> {
          if (FILE_EVENTS.contains(e.event())) {
            file(e.event(), data);
          }
        }
      }
    }

    private void file(String event, Map<String, Object> data) {
      counted++;
      boolean problem = switch (event) {
        case "file_error", "file_skipped" -> true;
        case "file_result" -> !OK_RESULTS.contains(String.valueOf(data.get("result")));
        default -> false;
      };
      boolean failed = event.equals("file_error")
          || event.equals("file_result") && problem && !"SKIPPED".equals(data.get("result"));
      if (failed) {
        countedFailed++;
      }
      Map<String, Object> entry = new LinkedHashMap<>(data);
      entry.put("event", event);
      if (event.equals("file_result") || event.equals("file_done")) {
        recent.addFirst(entry);
        if (recent.size() > RECENT) {
          recent.removeLast();
        }
      }
      if (problem && failures.size() < FAILURES) {
        failures.add(entry);
      }
    }

    synchronized TaskSnapshot snapshot(boolean details) {
      return new TaskSnapshot(id, kind, title, state, startedAt, finishedAt,
          Math.max(counted, progressDone), total, Math.max(countedFailed, progressFailed),
          details ? List.copyOf(recent) : List.of(), details ? List.copyOf(failures) : List.of(),
          details ? new ArrayList<>(associations) : List.of(), details ? result : null, error,
          details && transfer != null ? transfer.view(stop.stopped()) : null);
    }

    private static int intOf(Object value) {
      return value instanceof Number n ? n.intValue() : 0;
    }
  }
}
