package io.dcmknife.cli.text;

import io.dcmknife.cli.commands.DumpCommand.Summary;
import io.dcmknife.core.dump.DumpNode;
import io.dcmknife.core.dump.DumpResult;
import io.dcmknife.core.result.CommandResult;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

/** dump 的文本输出：类似 dcmdump 的缩进 tag 树，序列项目用 {@code >} 表示层级。 */
public final class DumpTextView {
  private static final String RULE = "────────────────────────────────────────";

  private DumpTextView() {}

  public static void render(CommandResult result, PrintStream out) {
    if (result.result() instanceof DumpResult r) {
      tree(r, out);
    } else if (result.result() instanceof Summary s) {
      out.println(RULE);
      out.println("共 " + s.total() + " 个文件，成功 " + (s.total() - s.failed()) + " 个，失败 "
          + s.failed() + " 个");
    }
  }

  public static void separator(PrintStream out, Path path) {
    out.println(RULE);
    out.println("# " + path);
  }

  public static void tree(DumpResult r, PrintStream out) {
    var meta = r.fileMeta();
    out.println("文件：" + r.path());
    if (meta != null) {
      out.println("传输语法：" + nullToDash(meta.transferSyntaxUid())
          + (meta.transferSyntaxName() == null ? "" : "（" + meta.transferSyntaxName() + "）"));
      if (meta.mediaStorageSopClassUid() == null) {
        out.println("文件元信息：无");
      } else {
        out.println("SOP Class：" + meta.mediaStorageSopClassUid());
        out.println("实现：" + nullToDash(meta.implementationClassUid()) + " "
            + nullToDash(meta.implementationVersionName()) + "，来源 AE："
            + nullToDash(meta.sourceAet()));
      }
    }
    out.println();
    nodes(r.dataset(), "", out);
    out.flush();
  }

  private static void nodes(List<DumpNode> nodes, String prefix, PrintStream out) {
    for (DumpNode n : nodes) {
      out.println(line(n, prefix));
      if (n.items() != null) {
        int i = 1;
        for (List<DumpNode> item : n.items()) {
          out.println(prefix + ">项目 #" + i++);
          nodes(item, prefix + ">", out);
        }
      }
    }
  }

  private static String line(DumpNode n, String prefix) {
    var sb = new StringBuilder(prefix).append(n.tag()).append(' ').append(n.vr());
    sb.append(" #").append(n.length() < 0 ? "-1" : Long.toString(n.length()));
    if (n.bulkData() != null) {
      sb.append(' ').append(n.bulkData());
    } else if (n.items() != null) {
      sb.append(' ').append(n.items().size()).append(" 个项目");
    } else {
      sb.append(" [").append(String.join("\\", n.values())).append(']');
    }
    if (n.keyword() != null) {
      sb.append(' ').append(n.keyword());
    } else if (n.privateCreator() != null) {
      sb.append(" 私有（").append(n.privateCreator()).append('）');
    }
    return sb.toString();
  }

  private static String nullToDash(String s) {
    return s == null || s.isBlank() ? "-" : s;
  }
}
