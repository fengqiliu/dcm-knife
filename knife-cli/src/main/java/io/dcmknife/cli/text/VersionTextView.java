package io.dcmknife.cli.text;

import io.dcmknife.cli.commands.VersionCommand.VersionInfo;
import io.dcmknife.core.result.CommandResult;
import java.io.PrintStream;

public final class VersionTextView implements TextView {
  @Override
  public void render(CommandResult r, PrintStream out) {
    VersionInfo v = (VersionInfo) r.result();
    out.println("dcmknife " + v.description());
    out.println("  版本：        " + v.version());
    out.println("  dcm4che 版本：" + v.dcm4cheVersion());
    out.println("  Java 版本：   " + v.javaVersion());
    out.println("  操作系统：    " + v.os() + " (" + v.arch() + ")");
  }
}
