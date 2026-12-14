package io.dcmknife.cli;

import io.dcmknife.cli.output.Format;
import io.dcmknife.cli.output.OutputWriter;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.KnifeWarning;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 一次命令执行的上下文：输出格式、流、事件接收方。 */
public final class CommandContext {
  private final GlobalOptions options;
  private final OutputWriter output;
  private final PrintStream err;
  private final EventSink events;
  private final StopSignal stop;
  private final boolean inProcess;
  private AppPaths paths;
  private final List<KnifeWarning> warnings = new ArrayList<>();

  public CommandContext(GlobalOptions options, PrintStream out, PrintStream err) {
    this(options, out, err, StopSignal.NEVER);
  }

  public CommandContext(GlobalOptions options, PrintStream out, PrintStream err, StopSignal stop) {
    this(options, out, err, stop, false);
  }

  /** @param inProcess 进程内调用（MCP 服务）：日志由调用方的进程配置，{@link Runner} 不重新配置 */
  public CommandContext(GlobalOptions options, PrintStream out, PrintStream err, StopSignal stop,
      boolean inProcess) {
    this.options = options;
    this.stop = stop;
    this.inProcess = inProcess;
    this.output = new OutputWriter(options.format(), out, err);
    this.err = err;
    this.events = output.eventSink(options.verbose());
  }

  public Format format() {
    return options.format();
  }

  public Path homeOption() {
    return options.home();
  }

  public AppPaths paths() {
    if (paths == null) {
      paths = AppPaths.resolve(homeOption(), System.getProperty("dcmknife.home"));
    }
    return paths;
  }

  /** 进程内调用方的停止信号；不支持停止的调用路径为 {@link StopSignal#NEVER}。 */
  public StopSignal stop() {
    return stop;
  }

  /** 是否为进程内调用（日志由调用方配置）。 */
  public boolean inProcess() {
    return inProcess;
  }

  public EventSink events() {
    return events;
  }

  /** 命令执行中产生、由 {@link Runner} 合并到结果中的警告（同一警告码只保留一条）。 */
  public synchronized void addWarning(KnifeWarning warning) {
    if (warnings.stream().noneMatch(w -> w.code().equals(warning.code()))) {
      warnings.add(warning);
    }
  }

  public synchronized List<KnifeWarning> warnings() {
    return List.copyOf(warnings);
  }

  public PrintStream err() {
    return err;
  }

  public boolean verbose() {
    return options.verbose();
  }

  public OutputWriter output() {
    return output;
  }
}
