package io.dcmknife.core.scp;

import io.dcmknife.core.result.KnifeWarning;
import java.util.List;

/**
 * 服务端运行汇总。
 *
 * @param exitReason {@code MAX_FILES}、{@code MAX_ASSOCIATIONS}、{@code IDLE_TIMEOUT}、{@code DURATION}、
 *     {@code INTERRUPTED}；运行中为 null
 * @param commitRequests 收到的存储承诺请求数，未启用存储承诺时为 null
 * @param commitReportsFailed 没能发出或没被接受的承诺回报数，未启用存储承诺时为 null
 * @param mppsCreated 接受的 MPPS N-CREATE 数，未启用 MPPS 时为 null
 * @param mppsSet 接受的 MPPS N-SET 数，未启用 MPPS 时为 null
 * @param mppsRejected 拒绝的 MPPS N-CREATE/N-SET 数，未启用 MPPS 时为 null
 */
public record ScpSummary(
    String aet, int port, int associations, int filesStored, int failures, long durationMs,
    String exitReason, List<KnifeWarning> warnings, Integer commitRequests, Integer commitReportsFailed,
    Integer mppsCreated, Integer mppsSet, Integer mppsRejected) {

  public ScpSummary {
    warnings = warnings == null ? List.of() : List.copyOf(warnings);
  }

  public ScpSummary(String aet, int port, int associations, int filesStored, int failures, long durationMs,
      String exitReason, List<KnifeWarning> warnings) {
    this(aet, port, associations, filesStored, failures, durationMs, exitReason, warnings, null, null, null, null,
        null);
  }

  public ScpSummary withExit(String reason, List<KnifeWarning> extraWarnings) {
    return new ScpSummary(aet, port, associations, filesStored, failures, durationMs, reason, extraWarnings,
        commitRequests, commitReportsFailed, mppsCreated, mppsSet, mppsRejected);
  }

  public ScpSummary withCommit(int requests, int reportsFailed) {
    return new ScpSummary(aet, port, associations, filesStored, failures, durationMs, exitReason, warnings,
        requests, reportsFailed, mppsCreated, mppsSet, mppsRejected);
  }

  public ScpSummary withMpps(int created, int set, int rejected) {
    return new ScpSummary(aet, port, associations, filesStored, failures, durationMs, exitReason, warnings,
        commitRequests, commitReportsFailed, created, set, rejected);
  }
}
