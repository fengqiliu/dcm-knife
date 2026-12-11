package io.dcmknife.core.result;

import java.util.ArrayList;
import java.util.List;

/**
 * 批量处理（edit、anon、charset fix）的汇总结果。
 *
 * @param failures 跳过和失败的文件明细，最多 {@value #MAX_FAILURES} 条
 */
public record BatchSummary(
    int total, int succeeded, int skipped, int failed, List<FileFailure> failures, long durationMs) {
  public static final int MAX_FAILURES = 100;

  public BatchSummary {
    failures = failures == null ? List.of() : List.copyOf(failures);
  }

  public record FileFailure(String path, String code, String message) {}

  /** 逐个文件累计结果。 */
  public static final class Collector {
    private final long start = System.nanoTime();
    private final List<FileFailure> failures = new ArrayList<>();
    private int total;
    private int succeeded;
    private int skipped;
    private int failed;

    public void succeeded() {
      total++;
      succeeded++;
    }

    public void skipped(FileFailure f) {
      total++;
      skipped++;
      record(f);
    }

    public void failed(FileFailure f) {
      total++;
      failed++;
      record(f);
    }

    public int done() {
      return total;
    }

    public int failedCount() {
      return failed;
    }

    private void record(FileFailure f) {
      if (failures.size() < MAX_FAILURES) {
        failures.add(f);
      }
    }

    public BatchSummary build() {
      return new BatchSummary(total, succeeded, skipped, failed, failures,
          (System.nanoTime() - start) / 1_000_000);
    }
  }
}
