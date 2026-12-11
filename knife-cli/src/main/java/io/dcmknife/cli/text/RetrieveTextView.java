package io.dcmknife.cli.text;

import io.dcmknife.cli.commands.RetrieveSupport.RetrieveView;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.result.CommandResult;
import java.io.PrintStream;

/** move/get 的文本输出：最终状态、子操作计数，get 另外列出保存的文件。 */
public final class RetrieveTextView {
  private RetrieveTextView() {}

  public static void render(CommandResult r, PrintStream out) {
    var v = (RetrieveView) r.result();
    if (!r.ok() && r.diagnosis() instanceof AssociationReport report && v.finalStatus() == null) {
      DiagnosisTextView.render(report, out);
      return;
    }
    boolean move = "move".equals(v.operation());
    out.println((move ? "C-MOVE → " + v.destinationAet() : "C-GET → " + v.outputDir()) + "（" + v.level() + "）"
        + (v.finalStatus() == null ? "" : "，最终状态 " + v.finalStatus().hex() + " " + v.finalStatus().messageZh()));
    out.println("子操作：完成 " + v.completed() + "，失败 " + v.failed() + "，警告 " + v.warning() + "，剩余 "
        + v.remaining());
    if (!move) {
      out.println("已保存 " + v.storedFiles().size() + " 个文件");
      v.storedFiles().forEach(f -> out.println("  " + f));
    }
    if (!v.failedSopInstanceUids().isEmpty()) {
      out.println("失败的 SOP 实例：");
      v.failedSopInstanceUids().forEach(u -> out.println("  " + u));
    }
  }
}
