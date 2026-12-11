package io.dcmknife.cli.text;

import io.dcmknife.core.result.CommandResult;
import java.io.PrintStream;

/** 把命令结果渲染成面向人的中文文本。 */
@FunctionalInterface
public interface TextView {
  void render(CommandResult r, PrintStream out);
}
