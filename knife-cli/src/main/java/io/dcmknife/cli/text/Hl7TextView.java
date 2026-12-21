package io.dcmknife.cli.text;

import io.dcmknife.cli.commands.DumpCommand;
import io.dcmknife.cli.commands.Hl7Command;
import io.dcmknife.core.hl7.Hl7Message;
import io.dcmknife.core.hl7.Hl7SendResult;
import io.dcmknife.core.result.CommandResult;
import java.io.PrintStream;

/** HL7 消息和发送结果的文本输出。 */
public final class Hl7TextView {
  private Hl7TextView() {}

  public static void dump(CommandResult r, PrintStream out) {
    if (!(r.result() instanceof Hl7Command.DumpResult result)) {
      return;
    }
    for (Object file : result.files()) {
      if (file instanceof DumpCommand.FileError e) {
        out.println("== " + e.path());
        out.println("!! 无法读取 [" + e.code() + "]：" + e.message());
      } else if (file instanceof Hl7Command.FileMessages f) {
        for (int i = 0; i < f.messages().size(); i++) {
          out.println("== " + f.path() + (f.messages().size() > 1 ? " 第 " + (i + 1) + " 条" : ""));
          message(f.messages().get(i), out);
        }
      }
    }
  }

  public static void send(CommandResult r, PrintStream out) {
    if (!(r.result() instanceof Hl7SendResult s)) {
      return;
    }
    out.println("发往 " + s.target() + "：共 " + s.total() + " 条，接受 " + s.accepted() + "，拒绝 " + s.rejected()
        + "，结果未知 " + s.unknown() + "，未发送 " + s.notSent());
    for (var item : s.items()) {
      String outcome = switch (item.outcome()) {
        case ACCEPTED -> "已接受";
        case REJECTED -> "被拒绝";
        case UNKNOWN -> "结果未知";
        case NOT_SENT -> "未发送";
      };
      out.println(outcome + "  " + plain(item.type()) + "  控制 ID " + plain(item.controlId()) + "  " + item.path()
          + " 第 " + item.index() + " 条"
          + (item.ack() == null ? "" : "  应答 " + item.ack().code() + " " + item.ack().messageZh()));
      if (item.error() != null) {
        out.println("  " + item.error().message()
            + (item.error().hint() == null ? "" : "（" + item.error().hint() + "）"));
      }
      if (item.ack() != null && item.error() != null) {
        segments(item.ack().message(), out);
      }
    }
  }

  private static void message(Hl7Message m, PrintStream out) {
    out.println("类型 " + plain(m.type()) + "，控制 ID " + plain(m.controlId()) + "，版本 " + plain(m.version()));
    out.println("编码：" + plain(m.charset().messageZh()));
    m.findings().forEach(f -> out.println("问题 " + f.code() + "：" + f.messageZh()));
    segments(m, out);
  }

  private static void segments(Hl7Message m, PrintStream out) {
    for (var s : m.segments()) {
      out.println(s.name() + (s.index() > 1 ? " [" + s.index() + "]" : ""));
      for (var f : s.fields()) {
        out.println("  " + f.hl7Path() + (f.name() == null ? "" : " " + f.name()) + "：" + plain(f.value()));
      }
    }
  }

  /** 换行写成 \n，去掉其他控制字符，消息内容不能影响终端。 */
  static String plain(String s) {
    return s == null ? "（无）" : s.replace("\n", "\\n").replaceAll("\\p{Cntrl}", "?");
  }
}
