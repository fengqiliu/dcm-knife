package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.commands.RetrieveSupport.RetrieveView;
import io.dcmknife.cli.text.RetrieveTextView;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.scu.Level;
import io.dcmknife.core.scu.RetrieveRequest;
import io.dcmknife.core.scu.RetrieveService;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "get", mixinStandardHelpOptions = true,
    description = "C-GET：在同一关联上从对方取回影像并保存到本地（Study Root）",
    footer = {"", "示例：",
        "  dcmknife get pacs --level STUDY -k StudyInstanceUID=1.2.3.4 -o ./retrieved",
        "  dcmknife get pacs --level IMAGE -k SOPInstanceUID=1.2.3.4.5 --sop-class 1.2.840.10008.5.1.4.1.1.481.1",
        "", "默认提议 22 个常见存储 SOP 类；对方要发送其他 SOP 类时用 --sop-class 追加。"})
public final class GetCommand implements Callable<Integer> {
  static final String NAME = "get";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;
  @Mixin NetworkOptions network;

  @Parameters(index = "0", paramLabel = "<节点>", description = "节点名，或 AE@主机:端口")
  String target;

  @Option(names = "--level", required = true, paramLabel = "<层级>", description = "STUDY、SERIES 或 IMAGE")
  Level level;

  @Option(names = {"-k", "--key"}, paramLabel = "<TAG=值>", description = "检索键，可重复")
  List<String> keys = new ArrayList<>();

  @Option(names = {"-o", "--output"}, paramLabel = "<目录>", description = "收图目录（默认 便携目录/data/retrieved）")
  Path output;

  @Option(names = "--sop-class", paramLabel = "<UID>", description = "追加提议的存储 SOP 类，可重复")
  List<String> sopClasses = new ArrayList<>();

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err(), parent.stop());
    return Runner.execute(ctx, NAME, this::run, RetrieveTextView::render);
  }

  private CommandResult run(CommandContext ctx) {
    var parsed = TagValueOptions.parse(keys, "-k");
    var node = network.resolve(ctx, target);
    network.callingAet(ctx); // 提前校验 --calling-ae
    Path dir = (output != null ? output : ctx.paths().retrieved()).toAbsolutePath();
    try (ScuConnector connector = network.connector(ctx)) {
      var r = new RetrieveService(EventSink.NOOP, ctx.stop()).get(connector,
          new RetrieveRequest(node, level, parsed, null, dir, null, sopClasses), ctx.events());
      var view = new RetrieveView("get", level.name(), null, dir.toString(), r.completed(), r.failed(),
          r.warning(), r.remaining(), r.finalStatus(), r.failedSopInstanceUids(), r.storedFiles());
      return RetrieveSupport.toResult(NAME, r, view,
          "常见原因是对方发送的 SOP 类没有协商，可用 --sop-class 追加；也可查看对方日志");
    }
  }
}
