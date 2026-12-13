package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.commands.RetrieveSupport.RetrieveView;
import io.dcmknife.cli.text.RetrieveTextView;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.scu.Level;
import io.dcmknife.core.scu.RetrieveRequest;
import io.dcmknife.core.scu.RetrieveService;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "move", mixinStandardHelpOptions = true,
    description = "C-MOVE：让对方 PACS 把影像发送到 --dest 指定的 AE（Study Root）",
    footer = {"", "示例：",
        "  dcmknife move pacs --dest MYSCP --level STUDY -k StudyInstanceUID=1.2.3.4",
        "  dcmknife move prod-pacs --dest MYSCP --level SERIES -k SeriesInstanceUID=1.2.3 --confirm-production prod-pacs",
        "", "对方 PACS 必须已配置 --dest 的 AE Title、IP 和端口；可先用 'dcmknife scp store' 启动接收端。"})
public final class MoveCommand implements Callable<Integer> {
  static final String NAME = "move";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;
  @Mixin NetworkOptions network;

  @Parameters(index = "0", paramLabel = "<节点>", description = "节点名，或 AE@主机:端口")
  String target;

  @Option(names = "--dest", required = true, paramLabel = "<AE>", description = "移动目标 AE Title（对方 PACS 中须已配置）")
  String dest;

  @Option(names = "--level", required = true, paramLabel = "<层级>", description = "STUDY、SERIES 或 IMAGE")
  Level level;

  @Option(names = {"-k", "--key"}, paramLabel = "<TAG=值>", description = "检索键，可重复")
  List<String> keys = new ArrayList<>();

  @Option(names = "--confirm-production", paramLabel = "<节点名>", description = "目标是生产节点时必填，须与节点名一致")
  String confirmProduction;

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err());
    return Runner.execute(ctx, NAME, this::run, RetrieveTextView::render);
  }

  private CommandResult run(CommandContext ctx) {
    var parsed = TagValueOptions.parse(keys, "-k");
    var node = network.resolve(ctx, target);
    network.callingAet(ctx); // 提前校验 --calling-ae
    try (ScuConnector connector = network.connector(ctx)) {
      var r = new RetrieveService(EventSink.NOOP, StopSignal.NEVER, new NodeStore(ctx.paths()).list()).move(connector,
          new RetrieveRequest(node, level, parsed, dest, null, confirmProduction, List.of()));
      var view = new RetrieveView("move", level.name(), dest, null, r.completed(), r.failed(), r.warning(),
          r.remaining(), r.finalStatus(), r.failedSopInstanceUids(), null);
      return RetrieveSupport.toResult(NAME, r, view,
          "对方向目标 AE 发送时部分失败，查看对方 PACS 和目标 AE 的日志");
    }
  }
}
