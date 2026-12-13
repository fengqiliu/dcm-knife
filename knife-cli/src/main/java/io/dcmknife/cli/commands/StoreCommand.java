package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.output.Format;
import io.dcmknife.cli.text.StoreTextView;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scu.StoreRequest;
import io.dcmknife.core.scu.StoreResult;
import io.dcmknife.core.scu.StoreService;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "store", mixinStandardHelpOptions = true, description = "批量发送影像（C-STORE），支持续传",
    footer = {"", "示例：",
        "  dcmknife store pacs 影像目录 --parallel 2",
        "  dcmknife store pacs --resume 20261211-093000-1a2b",
        "  dcmknife store prod-pacs 影像目录 --confirm-production prod-pacs"})
public final class StoreCommand implements Callable<Integer> {
  static final String NAME = "store";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;
  @Mixin NetworkOptions network;

  @Parameters(index = "0", paramLabel = "<节点>", description = "节点名，或 AE@主机:端口")
  String target;

  @Parameters(index = "1..*", arity = "0..*", paramLabel = "<文件或目录>", description = "要发送的文件或目录")
  List<Path> inputs = new ArrayList<>();

  @Option(names = "--parallel", paramLabel = "<N>", defaultValue = "1", description = "并发关联数（默认 1）")
  int parallel;

  @Option(names = "--resume", paramLabel = "<任务号>", description = "续传：只补发上次失败和未发送的文件")
  String resume;

  @Option(names = "--confirm-production", paramLabel = "<节点名>", description = "目标是生产节点时必填，须与节点名一致")
  String confirmProduction;

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err(), parent.stop());
    return Runner.execute(ctx, NAME, this::run, StoreTextView::summary);
  }

  private CommandResult run(CommandContext ctx) {
    if (parallel < 1 || parallel > 16) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--parallel 必须在 1 到 16 之间");
    }
    if (inputs.isEmpty() && resume == null) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请指定要发送的文件或目录，或用 --resume 续传");
    }
    Node node = network.resolve(ctx, target);
    network.callingAet(ctx); // 提前校验 --calling-ae
    var service = new StoreService(ctx.paths(), () -> network.connector(ctx),
        new NodeStore(ctx.paths()).list());
    EventSink sink = ctx.format() == Format.TEXT
        ? StoreTextView.eventPrinter(ctx.output().out()) : ctx.events();
    StoreResult r = service.run(new StoreRequest(node, inputs, parallel, resume, confirmProduction), sink,
        ctx.stop());
    if (r.failed() + r.notSent() > 0) {
      return CommandResult.failure(NAME, ErrorCode.PARTIAL_FAILURE.toError(
          r.failed() + " 个失败、" + r.notSent() + " 个未发送；可用 --resume " + r.jobId() + " 续传"), r);
    }
    return CommandResult.success(NAME, r);
  }
}
