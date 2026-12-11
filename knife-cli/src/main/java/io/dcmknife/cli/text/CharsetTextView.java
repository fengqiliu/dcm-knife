package io.dcmknife.cli.text;

import io.dcmknife.cli.commands.CharsetCommand.CheckSummary;
import io.dcmknife.cli.commands.CharsetCommand.FileReport;
import io.dcmknife.cli.commands.DumpCommand.FileError;
import io.dcmknife.core.charset.CharsetReport;
import io.dcmknife.core.charset.CharsetReport.Verdict;
import io.dcmknife.core.result.CommandResult;
import java.io.PrintStream;
import java.util.Map;

/** charset check 的文本输出：每个文件给出结论，有问题时列出各候选编码的解码结果。 */
public final class CharsetTextView {
  private CharsetTextView() {}

  public static void render(CommandResult result, PrintStream out) {
    if (result.result() instanceof CheckSummary s) {
      out.println("共 " + s.total() + " 个文件，字符集有问题 " + s.mismatched() + " 个，无法读取 "
          + s.failed() + " 个");
    }
  }

  public static void file(Object item, PrintStream out) {
    if (item instanceof FileError e) {
      out.println("[无法读取] " + e.path() + "：" + e.message());
      return;
    }
    FileReport fr = (FileReport) item;
    CharsetReport r = fr.report();
    out.println("[" + label(r.verdict()) + "] " + fr.path());
    out.println("  声明：" + (r.declared().isEmpty() ? "（未声明）" : String.join("\\", r.declared()))
        + (r.suggested() == null ? "" : "，建议：" + r.suggested()));
    out.println("  " + r.messageZh());
    if (r.verdict() == Verdict.OK || r.verdict() == Verdict.NO_NON_ASCII) {
      return;
    }
    for (CharsetReport.Field f : r.fields()) {
      out.println("  " + f.tag() + " " + f.vr() + " " + f.keyword());
      out.println("    原始字节：" + f.rawHex());
      for (Map.Entry<String, String> d : f.decodings().entrySet()) {
        String mark = f.validIn().contains(d.getKey()) ? "√" : "×";
        out.println("    " + mark + " " + pad(d.getKey()) + d.getValue());
      }
    }
  }

  private static String label(Verdict v) {
    return switch (v) {
      case OK -> "一致";
      case NO_NON_ASCII -> "纯 ASCII";
      case UNDECLARED_NON_ASCII -> "未声明";
      case MISMATCH_SUSPECTED -> "疑似不一致";
    };
  }

  private static String pad(String code) {
    return String.format("%-16s", code);
  }
}
