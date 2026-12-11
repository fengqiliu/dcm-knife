package io.dcmknife.cli;

import io.dcmknife.cli.output.Format;
import io.dcmknife.cli.output.OutputWriter;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.event.EventSink;
import java.io.PrintStream;
import java.nio.file.Path;

/** 一次命令执行的上下文：输出格式、流、事件接收方。 */
public final class CommandContext {
  private final GlobalOptions options;
  private final OutputWriter output;
  private final PrintStream err;
  private final EventSink events;
  private AppPaths paths;

  public CommandContext(GlobalOptions options, PrintStream out, PrintStream err) {
    this.options = options;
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

  public EventSink events() {
    return events;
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
