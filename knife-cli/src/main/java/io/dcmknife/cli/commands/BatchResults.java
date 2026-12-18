package io.dcmknife.cli.commands;

import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;

/** 批量命令（edit、anon、transcode、charset fix）统一的结果映射：有失败时为 PARTIAL_FAILURE（退出码 1），只有跳过不算失败。 */
public final class BatchResults {
  private BatchResults() {}

  public static CommandResult toResult(String command, BatchSummary summary) {
    if (summary.failed() == 0) {
      return CommandResult.success(command, summary);
    }
    return CommandResult.failure(command,
        ErrorCode.PARTIAL_FAILURE.toError(summary.failed() + " 个文件处理失败"), summary);
  }
}
