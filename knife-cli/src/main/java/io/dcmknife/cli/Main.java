package io.dcmknife.cli;

import io.dcmknife.cli.output.Format;
import io.dcmknife.cli.output.OutputWriter;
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
    Format format = Format.sniff(Arrays.asList(args));
    PrintStream helpOut = format.isJson() ? err : out;
    CommandLine cl = new CommandLine(new KnifeCommand(out, err));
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
