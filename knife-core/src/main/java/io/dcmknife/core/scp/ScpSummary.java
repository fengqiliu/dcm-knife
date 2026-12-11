package io.dcmknife.core.scp;

import io.dcmknife.core.result.KnifeWarning;
import java.util.List;

/**
 * 服务端运行汇总。
 *
 * @param exitReason {@code MAX_FILES}、{@code MAX_ASSOCIATIONS}、{@code IDLE_TIMEOUT}、{@code DURATION}、
 *     {@code INTERRUPTED}；运行中为 null
 */
public record ScpSummary(
    String aet, int port, int associations, int filesStored, int failures, long durationMs,
    String exitReason, List<KnifeWarning> warnings) {

  public ScpSummary {
    warnings = warnings == null ? List.of() : List.copyOf(warnings);
  }

  public ScpSummary withExit(String reason, List<KnifeWarning> extraWarnings) {
    return new ScpSummary(aet, port, associations, filesStored, failures, durationMs, reason, extraWarnings);
  }
}
