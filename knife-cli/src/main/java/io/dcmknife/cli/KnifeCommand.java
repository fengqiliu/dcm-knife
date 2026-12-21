package io.dcmknife.cli;

import io.dcmknife.cli.commands.AnonCommand;
import io.dcmknife.cli.commands.CapabilitiesCommand;
import io.dcmknife.cli.commands.CharsetCommand;
import io.dcmknife.cli.commands.CommitCommand;
import io.dcmknife.cli.commands.DumpCommand;
import io.dcmknife.cli.commands.EchoCommand;
import io.dcmknife.cli.commands.EditCommand;
import io.dcmknife.cli.commands.FindCommand;
import io.dcmknife.cli.commands.GenCommand;
import io.dcmknife.cli.commands.GetCommand;
import io.dcmknife.cli.commands.Hl7Command;
import io.dcmknife.cli.commands.McpCommand;
import io.dcmknife.cli.commands.MoveCommand;
import io.dcmknife.cli.commands.MppsCommand;
import io.dcmknife.cli.commands.NodeCommand;
import io.dcmknife.cli.commands.SchemaCommand;
import io.dcmknife.cli.commands.ScpCommand;
import io.dcmknife.cli.commands.StoreCommand;
import io.dcmknife.cli.commands.TranscodeCommand;
import io.dcmknife.cli.commands.UiCommand;
import io.dcmknife.cli.commands.VersionCommand;
import io.dcmknife.core.event.StopSignal;
import java.io.PrintStream;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/** 顶层命令。子命令通过 {@code @ParentCommand} 取得 stdout/stderr。 */
@Command(
    name = "dcmknife",
    mixinStandardHelpOptions = true,
    description = "DICOM 对接调试工具",
    subcommands = {VersionCommand.class, NodeCommand.class, DumpCommand.class,
        CharsetCommand.class, EditCommand.class, AnonCommand.class, GenCommand.class,
        TranscodeCommand.class, EchoCommand.class, ScpCommand.class, StoreCommand.class, CommitCommand.class, MppsCommand.class,
        Hl7Command.class,
        FindCommand.class, MoveCommand.class, GetCommand.class,
        CapabilitiesCommand.class, SchemaCommand.class, UiCommand.class, McpCommand.class})
public final class KnifeCommand implements Callable<Integer> {
  private final PrintStream out;
  private final PrintStream err;
  private final StopSignal stop;
  private final boolean inProcess;

  @Spec CommandSpec spec;

  public KnifeCommand(PrintStream out, PrintStream err) {
    this(out, err, new StopSignal());
  }

  public KnifeCommand(PrintStream out, PrintStream err, StopSignal stop) {
    this(out, err, stop, false);
  }

  /** @param inProcess 进程内调用（MCP 服务）：日志由调用方配置，命令不重新配置 */
  public KnifeCommand(PrintStream out, PrintStream err, StopSignal stop, boolean inProcess) {
    this.out = out;
    this.err = err;
    this.stop = stop;
    this.inProcess = inProcess;
  }

  /** 本次执行的命令上下文。 */
  public CommandContext context(GlobalOptions global) {
    return new CommandContext(global, out, err, stop, inProcess);
  }

  /** 进程内调用方的停止信号；命令行下不会被触发（Ctrl+C 仍走各命令的关闭钩子）。 */
  public StopSignal stop() {
    return stop;
  }

  public PrintStream out() {
    return out;
  }

  public PrintStream err() {
    return err;
  }

  /** 没有给子命令：打印用法，按参数错误返回。 */
  @Override
  public Integer call() {
    spec.commandLine().usage(err);
    return ErrorCodes.INVALID_ARGUMENT_EXIT;
  }

  static final class ErrorCodes {
    static final int INVALID_ARGUMENT_EXIT =
        io.dcmknife.core.result.ErrorCode.INVALID_ARGUMENT.exitCode();

    private ErrorCodes() {}
  }
}
