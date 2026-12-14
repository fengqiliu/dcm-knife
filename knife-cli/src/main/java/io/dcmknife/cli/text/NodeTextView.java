package io.dcmknife.cli.text;

import io.dcmknife.cli.commands.NodeCommand.ChangedNode;
import io.dcmknife.cli.commands.NodeCommand.ListedNodes;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.result.CommandResult;
import java.io.PrintStream;

public final class NodeTextView {
  private NodeTextView() {}

  public static void listed(CommandResult result, PrintStream out) {
    var nodes = ((ListedNodes) result.result()).nodes();
    if (nodes.isEmpty()) {
      out.println("暂无节点");
    } else {
      nodes.forEach(node -> out.println(summary(node)));
    }
  }

  public static void added(CommandResult result, PrintStream out) {
    out.println("已保存节点 " + summary(((ChangedNode) result.result()).node()));
  }

  public static void removed(CommandResult result, PrintStream out) {
    out.println("已删除节点 " + summary(((ChangedNode) result.result()).node()));
  }

  private static String summary(Node node) {
    return "%s  %s@%s:%d  %s%s".formatted(node.name(), node.aet(), node.host(), node.port(),
        (node.production() ? "[生产]" : "[非生产]")
            + (!node.tls().enabled() ? "" : node.tls().insecure() ? "  [TLS 不校验证书]" : "  [TLS]"),
        node.description() == null || node.description().isBlank() ? "" : "  " + node.description());
  }
}
