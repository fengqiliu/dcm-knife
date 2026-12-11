package io.dcmknife.cli.commands;

import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scu.RetrieveService.RetrieveResult;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** move 和 get 共用的键解析与结果组装。 */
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

  static Map<TagPath, String> parseKeys(List<String> keys) {
    Map<TagPath, String> parsed = new LinkedHashMap<>();
    for (String k : keys) {
      int eq = k.indexOf('=');
      if (eq <= 0) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "-k 需要写成 TAG=值，当前为 '" + k + "'");
      }
      parsed.put(TagPath.parse(k.substring(0, eq)), k.substring(eq + 1));
    }
    return parsed;
  }

  /**
   * 关联出错或最终状态为失败时报错（DIMSE_FAILURE 等）；有子操作失败但同时也有完成的（对方可能用 0xA702 或 0xB000
   * 报告），或最终状态不是失败时，按 PARTIAL_FAILURE 处理。
   */
  static CommandResult toResult(String command, RetrieveResult r, RetrieveView view, String partialHint) {
    CommandResult result;
    boolean partial = r.failed() > 0 && r.completed() > 0;
    if (r.error() != null && !(partial && ErrorCode.DIMSE_FAILURE.name().equals(r.error().code()))) {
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

  private static String failedHint(RetrieveResult r) {
    return r.failedSopInstanceUids().isEmpty() ? "" : "；失败的 SOP 实例见 failedSopInstanceUids";
  }
}
