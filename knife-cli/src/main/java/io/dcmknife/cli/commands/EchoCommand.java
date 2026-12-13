package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.DiagnosisTextView;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.scu.EchoService;
import java.io.PrintStream;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "echo", mixinStandardHelpOptions = true, description = "C-ECHO 测试连通性，并输出协商诊断")
public final class EchoCommand implements Callable<Integer> {
  static final String NAME = "echo";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;
  @Mixin NetworkOptions network;

  @Parameters(index = "0", paramLabel = "<节点>", description = "节点名，或 AE@主机:端口")
  String target;

  /** echo 的结果；关联没有建立时 status 为 null。 */
  public record EchoView(String node, String aet, String host, int port, String callingAet, StatusInfo status) {}

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err(), parent.stop());
    return Runner.execute(ctx, NAME, this::run, EchoCommand::render);
  }

  private CommandResult run(CommandContext ctx) {
    Node node = network.resolve(ctx, target);
    try (ScuConnector connector = network.connector(ctx)) {
      var r = new EchoService(ctx.stop()).echo(connector, node);
      var view = new EchoView(node.name(), node.aet(), node.host(), node.port(), connector.callingAet(),
          r.status());
      CommandResult result = r.ok() ? CommandResult.success(NAME, view)
          : CommandResult.failure(NAME, r.error(), view);
      return result.withDiagnosis(r.report());
    }
  }

  private static void render(CommandResult r, PrintStream out) {
    var v = (EchoView) r.result();
    String target = (v.node() == null ? "" : v.node() + " ") + v.aet() + "@" + v.host() + ":" + v.port();
    if (r.ok()) {
      out.println("C-ECHO 成功：" + v.callingAet() + " → " + target);
    } else {
      out.println("C-ECHO 失败：" + v.callingAet() + " → " + target
          + (v.status() == null ? "" : "，状态 " + v.status().hex() + " " + v.status().messageZh()));
    }
    if (r.diagnosis() instanceof AssociationReport report) {
      DiagnosisTextView.render(report, out);
    }
  }
}
