package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.Hl7TextView;
import io.dcmknife.core.charset.CharsetReport.Verdict;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.config.ProductionGuard;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.hl7.Hl7Files;
import io.dcmknife.core.hl7.Hl7Inspector;
import io.dcmknife.core.hl7.Hl7Message;
import io.dcmknife.core.hl7.Hl7Sender;
import io.dcmknife.core.hl7.Hl7Target;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.result.WarningCodes;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "hl7", mixinStandardHelpOptions = true, description = "查看和发送 HL7 v2 消息（模拟接收见 scp hl7）",
    subcommands = {Hl7Command.Dump.class, Hl7Command.Send.class})
public final class Hl7Command implements Callable<Integer> {
  static final String NAME = "hl7";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  /** 一个文件中的全部消息。 */
  public record FileMessages(String path, List<Hl7Message> messages) {}

  /** {@code files} 的元素为 {@link FileMessages} 或 {@link DumpCommand.FileError}。 */
  public record DumpResult(List<Object> files, int total, int failed) {}

  @Override
  public Integer call() {
    return Runner.execute(context(), NAME, ctx -> {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请选择 hl7 dump 或 hl7 send");
    }, null);
  }

  CommandContext context() {
    return parent.context(global);
  }

  @Command(name = "dump", mixinStandardHelpOptions = true,
      description = "按段和字段列出 HL7 v2 消息，检查 MSH-18 声明的编码与内容是否一致")
  public static final class Dump implements Callable<Integer> {
    @ParentCommand Hl7Command parent;

    @Parameters(arity = "1..*", paramLabel = "<文件>", description = "HL7 消息文件，一个文件可含多条消息")
    List<Path> inputs;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, this::run, Hl7TextView::dump);
    }

    private CommandResult run(CommandContext ctx) {
      List<Object> files = new ArrayList<>();
      KnifeException first = null;
      int failed = 0;
      for (Path input : inputs) {
        if (ctx.stop().stopped()) {
          return CommandResult.failure(NAME, ErrorCode.STOPPED.toError("剩余文件未读取"),
              new DumpResult(files, files.size(), failed));
        }
        try {
          files.add(new FileMessages(input.toString(),
              Hl7Files.read(input).stream().map(Hl7Inspector::inspect).toList()));
        } catch (KnifeException e) {
          failed++;
          first = first == null ? e : first;
          var error = e.toError();
          files.add(new DumpCommand.FileError(input.toString(), error.code(), error.message()));
        }
      }
      var result = new DumpResult(files, files.size(), failed);
      if (failed == 0) {
        return CommandResult.success(NAME, result);
      }
      return CommandResult.failure(NAME, files.size() == 1 ? first.toError()
          : ErrorCode.PARTIAL_FAILURE.toError(failed + " 个文件无法读取"), result);
    }
  }

  @Command(name = "send", mixinStandardHelpOptions = true,
      description = "用 MLLP 发送 HL7 v2 消息并解释应答；没有收到有效应答时停止，不自动重发")
  public static final class Send implements Callable<Integer> {
    @ParentCommand Hl7Command parent;

    @Parameters(index = "0", paramLabel = "<节点名|主机:端口>", description = "对方 HL7 接口：主机:端口，或已保存的节点名")
    String target;

    @Parameters(index = "1..*", arity = "1..*", paramLabel = "<文件>", description = "HL7 消息文件，按顺序发送其中的全部消息")
    List<Path> inputs;

    @Option(names = "--connect-timeout", paramLabel = "<秒>", description = "建立连接的超时（默认 5 秒）")
    Integer connectTimeoutSeconds;

    @Option(names = "--response-timeout", paramLabel = "<秒>", description = "等待每条应答的超时（默认 30 秒）")
    Integer responseTimeoutSeconds;

    @Option(names = "--confirm-production", paramLabel = "<节点名>",
        description = "目标主机与某个生产节点相同（不论端口）时须填写该生产节点名")
    String confirmProduction;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, this::run, Hl7TextView::send);
    }

    private CommandResult run(CommandContext ctx) {
      Timeouts timeouts = NetworkOptions.timeouts(connectTimeoutSeconds, responseTimeoutSeconds);
      var nodes = new NodeStore(ctx.paths());
      var node = Hl7Target.resolve(target, nodes);
      ProductionGuard.checkHost(node, nodes.list(), confirmProduction);
      var messages = Hl7Sender.load(inputs);
      long suspicious = messages.stream().map(m -> Hl7Inspector.inspect(m.message()).charset().verdict())
          .filter(v -> v == Verdict.UNDECLARED_NON_ASCII || v == Verdict.MISMATCH_SUSPECTED).count();
      if (suspicious > 0) {
        ctx.addWarning(WarningCodes.HL7_CHARSET.toWarning(suspicious + " 条"));
      }
      var result = Hl7Sender.send(node, messages, timeouts, EventSink.NOOP, ctx.stop());
      return result.error().map(e -> CommandResult.failure(NAME, e, result))
          .orElseGet(() -> CommandResult.success(NAME, result));
    }
  }
}
