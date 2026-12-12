package io.dcmknife.server;

import io.dcmknife.core.event.KnifeEvent;
import java.util.List;
import java.util.Map;

/** 仅在 Task 的同步方法中更新，记录级和实例级计数互相独立。 */
final class RetrieveProgress {
  record Batch(String queryId, String source, String level, List<Integer> rows, String destination,
      String output, List<String> extra) {}
  record View(Batch batch, Integer row, Map<String, Object> pending, String cancel, boolean stopRequested,
      int received, int duplicates, long elapsedMs, int completed, int warnings, int failedInstances,
      List<Integer> retryRows, List<Integer> unstarted, String retryTaskId) {}

  private final long started = System.nanoTime();
  private long elapsed;
  private Batch batch;
  private Integer row;
  private Map<String, Object> pending;
  private String cancel;
  private int received;
  private int duplicates;
  private int completed;
  private int warnings;
  private int failed;
  private final java.util.ArrayList<Integer> unfinished = new java.util.ArrayList<>();
  private int attempted;
  String retryTaskId;

  void accept(KnifeEvent event) {
    var data = event.data();
    switch (event.event()) {
      case "retrieve_batch" -> batch = (Batch) data.get("batch");
      case "retrieve_row" -> {
        row = (Integer) data.get("row");
        pending = null;
        cancel = null;
      }
      case "retrieve_pending" -> pending = data;
      case "retrieve_cancel" -> cancel = (String) data.get("cancel");
      case "file_stored" -> {
        received++;
        if (Boolean.TRUE.equals(data.get("duplicate"))) duplicates++;
      }
      case "retrieve_done" -> {
        completed += (Integer) data.get("completed");
        warnings += (Integer) data.get("warning");
        failed += (Integer) data.get("failed");
        if (Boolean.TRUE.equals(data.get("retry"))) unfinished.add(row);
        attempted++;
        row = null;
        pending = null;
      }
      default -> {}
    }
  }

  boolean hasUnfinished() {
    return !unfinished.isEmpty();
  }

  void finish() {
    elapsed = Math.max(1, (System.nanoTime() - started) / 1_000_000);
  }

  View view(boolean stopped) {
    var skipped = elapsed > 0 && batch != null ? batch.rows().subList(attempted, batch.rows().size())
        : List.<Integer>of();
    var retry = new java.util.ArrayList<>(unfinished);
    retry.addAll(skipped);
    return new View(batch, row, pending, cancel, stopped, received, duplicates,
        elapsed > 0 ? elapsed : (System.nanoTime() - started) / 1_000_000, completed, warnings, failed,
        List.copyOf(retry), List.copyOf(skipped), retryTaskId);
  }
}
