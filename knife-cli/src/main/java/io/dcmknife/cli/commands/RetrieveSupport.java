package io.dcmknife.cli.commands;

import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.scu.RetrieveService.RetrieveResult;
import java.util.List;

/** move 和 get 共用的结果组装。 */
public final class RetrieveSupport {
  private RetrieveSupport() {}

  /**
   * move/get 的 result（诊断报告放在外层 diagnosis）。
   *
   * @param destinationAet 仅 move
   * @param outputDir 仅 get
   * @param storedFiles 仅 get
   */
  public record RetrieveView(String operation, String level, String destinationAet, String outputDir, int completed,
      int failed, int warning, int remaining, StatusInfo finalStatus, List<String> failedSopInstanceUids,
      List<String> storedFiles) {}

  /**
   * 关联出错或最终状态为失败时报错（DIMSE_FAILURE 等）。只有一种失败状态会降级为 PARTIAL_FAILURE：最终状态是
   * 0xB000 或 0xA702（对方用它们报告“部分子操作失败”），并且确有失败（failed&gt;0）和成功或警告（completed+warning&gt;0）。
   * 其他失败状态（0xC000、0xA801 等）一律保持 DIMSE_FAILURE。没有错误但 failed&gt;0 时也是 PARTIAL_FAILURE，避免漏报。
   */
  static CommandResult toResult(String command, RetrieveResult r, RetrieveView view, String partialHint) {
    CommandResult result;
    if (r.error() != null && !isPartialFailureStatus(r)) {
      result = CommandResult.failure(command, r.error(), view);
    } else if (r.failed() > 0) {
      KnifeError base = ErrorCode.PARTIAL_FAILURE.toError(
          r.failed() + " 个子操作失败、" + r.completed() + " 个完成" + failedHint(r));
      result = CommandResult.failure(command, new KnifeError(base.code(), base.message(), partialHint), view);
    } else {
      result = CommandResult.success(command, view);
    }
    return result.withDiagnosis(r.report());
  }

  private static boolean isPartialFailureStatus(RetrieveResult r) {
    if (r.failed() <= 0 || r.completed() + r.warning() <= 0 || r.finalStatus() == null
        || !ErrorCode.DIMSE_FAILURE.name().equals(r.error().code())) {
      return false;
    }
    String hex = r.finalStatus().hex();
    return "0xB000".equals(hex) || "0xA702".equals(hex);
  }

  private static String failedHint(RetrieveResult r) {
    return r.failedSopInstanceUids().isEmpty() ? "" : "；失败的 SOP 实例见 failedSopInstanceUids";
  }
}
