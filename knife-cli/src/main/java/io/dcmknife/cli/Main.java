package io.dcmknife.cli;

import io.dcmknife.cli.output.Format;
import io.dcmknife.cli.output.OutputWriter;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.util.Arrays;
import picocli.CommandLine;
import picocli.CommandLine.MissingParameterException;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.UnmatchedArgumentException;

/** 程序入口。 */
public final class Main {
  private Main() {}

  public static void main(String[] args) {
    if (System.getProperty("java.awt.headless") == null) {
      System.setProperty("java.awt.headless", "true");
    }
    System.exit(run(args, System.out, System.err));
  }

  /** 供测试注入输出流。不读 stdin。 */
  public static int run(String[] args, PrintStream out, PrintStream err) {
    return run(args, out, err, new StopSignal(), false);
  }

  /**
   * 进程内调用（如 MCP 服务）：{@code stop} 被触发后，支持停止的命令（store、anon、edit、gen、transcode、get、move、
   * charset fix、scp）在当前文件或子操作之后结束，照常输出结果。每次调用使用新的信号。日志由调用方的进程配置，
   * 命令不重新配置日志（否则会替换掉调用方和其他进程内任务的日志文件）。
   */
  public static int run(String[] args, PrintStream out, PrintStream err, StopSignal stop) {
    return run(args, out, err, stop, true);
  }

  private static int run(String[] args, PrintStream out, PrintStream err, StopSignal stop, boolean inProcess) {
    Format format = Format.sniff(Arrays.asList(args));
    PrintStream helpOut = format.isJson() ? err : out;
    CommandLine cl = new CommandLine(new KnifeCommand(out, err, stop, inProcess));
    cl.setOut(new PrintWriter(helpOut, true, helpOut.charset()));
    cl.setErr(new PrintWriter(err, true, err.charset()));
    cl.setCaseInsensitiveEnumValuesAllowed(true);
    cl.setParameterExceptionHandler((ex, rawArgs) -> handleParameterError(ex, rawArgs, out, err));
    return cl.execute(args);
  }

  private static int handleParameterError(
      ParameterException ex, String[] rawArgs, PrintStream out, PrintStream err) {
    Format format = Format.sniff(Arrays.asList(rawArgs));
    CommandLine commandLine = ex.getCommandLine();
    while (commandLine.getParent() != null && commandLine.getParent().getParent() != null) {
      commandLine = commandLine.getParent();
    }
    String command = commandLine.getCommandName();
    CommandResult r =
        CommandResult.failure(command, ErrorCode.INVALID_ARGUMENT.toError(parameterDetail(ex)), null);
    new OutputWriter(format, out, err).write(r, null);
    if (format == Format.TEXT) {
      ex.getCommandLine().usage(err);
    }
    return r.exitCode();
  }

  private static String parameterDetail(ParameterException ex) {
    if (ex instanceof UnmatchedArgumentException unmatched) {
      return "无法识别的参数：" + String.join("、", unmatched.getUnmatched());
    }
    if (ex instanceof MissingParameterException missing) {
      return "缺少必填参数或参数值：" + missing.getMissing();
    }
    return ex.getMessage();
  }
}
