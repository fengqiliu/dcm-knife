package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.NodeTextView;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeRef;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "node", description = "管理 DICOM 节点", mixinStandardHelpOptions = true,
    subcommands = {NodeCommand.Add.class, NodeCommand.ListNodes.class, NodeCommand.Remove.class})
public final class NodeCommand implements Callable<Integer> {
  private static final String NAME = "node";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  public record ListedNodes(List<Node> nodes) {}

  public record ChangedNode(Node node) {}

  @Override
  public Integer call() {
    return Runner.execute(context(), NAME, ctx -> {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请选择 node add、node list 或 node rm");
    }, null);
  }

  private CommandContext context() {
    return parent.context(global);
  }

  @Command(name = "add", description = "添加节点", mixinStandardHelpOptions = true)
  public static final class Add implements Callable<Integer> {
    @ParentCommand NodeCommand parent;
    @Parameters(index = "0", paramLabel = "<节点名>", description = "节点名")
    String name;
    @Parameters(index = "1", paramLabel = "<AE@主机:端口>", description = "DICOM 节点地址")
    String address;
    @Option(names = "--production", description = "标记为生产节点")
    boolean production;
    @Option(names = "--description", paramLabel = "<说明>", description = "节点说明")
    String description;
    @Option(names = "--force", description = "覆盖同名节点")
    boolean force;
    @Option(names = "--tls", description = "使用 DICOM TLS 连接该节点")
    boolean tls;
    @Option(names = "--tls-insecure", description = "使用 TLS 但不校验对方证书（仅用于排查，隐含 --tls）")
    boolean tlsInsecure;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, ctx -> {
        var target = NodeRef.parse(address);
        if (!target.isAdHoc()) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "节点地址须使用 AE@主机:端口 格式");
        }
        var node = new Node(name, target.aet(), target.host(), target.port(), production, description,
            new Node.TlsConfig(tls || tlsInsecure, tlsInsecure));
        return CommandResult.success(NAME, new ChangedNode(new NodeStore(ctx.paths()).add(node, force)));
      }, NodeTextView::added);
    }
  }

  @Command(name = "list", description = "列出已保存的节点", mixinStandardHelpOptions = true)
  public static final class ListNodes implements Callable<Integer> {
    @ParentCommand NodeCommand parent;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, ctx ->
          CommandResult.success(NAME, new ListedNodes(new NodeStore(ctx.paths()).list())),
          NodeTextView::listed);
    }
  }

  @Command(name = "rm", description = "删除已保存的节点", mixinStandardHelpOptions = true)
  public static final class Remove implements Callable<Integer> {
    @ParentCommand NodeCommand parent;
    @Parameters(index = "0", paramLabel = "<节点名>", description = "节点名")
    String name;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, ctx ->
          CommandResult.success(NAME, new ChangedNode(new NodeStore(ctx.paths()).remove(name))),
          NodeTextView::removed);
    }
  }
}
