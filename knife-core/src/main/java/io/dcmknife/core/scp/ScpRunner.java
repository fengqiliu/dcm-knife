package io.dcmknife.core.scp;

import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.result.KnifeWarning;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 运行一个或多个服务端，直到满足退出条件或被要求停止（如 Ctrl+C），然后全部停止并返回汇总。
 *
 * <p>退出条件的计数来自事件：用 {@link #counting(ScpExitCondition, EventSink)} 包一层再交给服务端。
 */
public final class ScpRunner {
  private static final long POLL_MS = 100;

  private volatile String stopReason;
  /** 正在 start() 中的服务端，停止时通知它中止启动。 */
  private volatile Startable starting;
  private final CountDownLatch done = new CountDownLatch(1);

  /**
   * 包装事件接收方：{@code file_stored} 和 {@code association} 事件会更新退出条件的计数；本机发起的
   * {@code association}（{@code outbound: true}，如存储承诺回报）不计入。{@code commit_request}、
   * {@code commit_report}、{@code mpps_received} 只刷新空闲计时。HL7 接收端的 {@code hl7_received} 按文件计，
   * {@code hl7_connection} 按关联计。
   */
  public static EventSink counting(ScpExitCondition cond, EventSink downstream) {
    return e -> {
      switch (e.event()) {
        case "file_stored", "hl7_received" -> cond.onFileStored();
        case "hl7_connection" -> cond.onAssociationClosed();
        case "association" -> {
          if (!Boolean.TRUE.equals(e.data().get("outbound"))) {
            cond.onAssociationClosed();
          }
        }
        case "commit_request", "commit_report", "mpps_received" -> cond.onActivity();
        default -> { }
      }
      downstream.emit(e);
    };
  }

  /** 阻塞运行。{@code warnings} 会并入汇总。 */
  public ScpSummary runUntil(List<Startable> scps, ScpExitCondition cond, EventSink events,
      List<KnifeWarning> warnings) {
    List<Startable> started = new ArrayList<>();
    try {
      for (Startable scp : scps) {
        if (stopReason != null) {
          break;
        }
        starting = scp;
        if (stopReason != null) {
          scp.cancelStart();
        }
        try {
          scp.start();
        } finally {
          starting = null;
        }
        started.add(scp);
      }
      if (started.isEmpty()) {
        started.addAll(scps); // 在启动前就被停止：汇总仍按未监听的服务端输出
      }
      String reason;
      while (true) {
        if (stopReason != null) {
          reason = stopReason;
          break;
        }
        if (started.stream().anyMatch(Startable::busy)) {
          cond.onActivity();
        }
        Optional<String> reached = cond.reached(Instant.now());
        if (reached.isPresent()) {
          reason = reached.get();
          break;
        }
        try {
          Thread.sleep(POLL_MS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          reason = ScpExitCondition.INTERRUPTED;
          break;
        }
      }
      for (Startable scp : started) {
        scp.stop();
      }
      return combine(started, reason, warnings);
    } catch (RuntimeException e) {
      for (Startable scp : started) {
        scp.stop();
      }
      throw e;
    } finally {
      done.countDown();
    }
  }

  /** 要求停止（例如 Ctrl+C），并等待运行结束，最多等 {@code timeoutMs} 毫秒。 */
  public void stop(String reason, long timeoutMs) {
    stopReason = reason;
    Startable s = starting;
    if (s != null) {
      s.cancelStart();
    }
    try {
      done.await(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static ScpSummary combine(List<Startable> scps, String reason, List<KnifeWarning> warnings) {
    ScpSummary first = scps.getFirst().summary();
    int associations = 0;
    int files = 0;
    int failures = 0;
    Integer[] extra = new Integer[5];
    for (Startable scp : scps) {
      ScpSummary s = scp.summary();
      associations += s.associations();
      files += s.filesStored();
      failures += s.failures();
      Integer[] values = {s.commitRequests(), s.commitReportsFailed(), s.mppsCreated(), s.mppsSet(),
          s.mppsRejected()};
      for (int i = 0; i < extra.length; i++) {
        if (values[i] != null) {
          extra[i] = (extra[i] == null ? 0 : extra[i]) + values[i];
        }
      }
    }
    return new ScpSummary(first.aet(), first.port(), associations, files, failures, first.durationMs(), reason,
        warnings, extra[0], extra[1], extra[2], extra[3], extra[4]);
  }
}
