package io.dcmknife.cli.text;

import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.CommandResult;
import java.io.PrintStream;

/** 批量命令（edit、anon、charset fix）的汇总文本。 */
public final class BatchTextView {
  private BatchTextView() {}

  public static void render(CommandResult result, PrintStream out) {
    if (!(result.result() instanceof BatchSummary s)) {
      return;
    }
    out.println("共 " + s.total() + " 个文件：成功 " + s.succeeded() + " 个，跳过 " + s.skipped()
        + " 个，失败 " + s.failed() + " 个，用时 " + s.durationMs() + " 毫秒");
    for (BatchSummary.FileFailure f : s.failures()) {
      out.println("  [" + f.code() + "] " + f.path() + "：" + f.message());
    }
    int hidden = s.skipped() + s.failed() - s.failures().size();
    if (hidden > 0) {
      out.println("  ……另有 " + hidden + " 条未列出");
    }
  }
}
