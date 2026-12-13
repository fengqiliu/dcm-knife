package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.VersionTextView;
import io.dcmknife.core.result.CommandResult;
import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import java.util.concurrent.Callable;
import org.dcm4che3.data.Implementation;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.ParentCommand;

@Command(name = "version", mixinStandardHelpOptions = true, description = "显示版本信息")
public final class VersionCommand implements Callable<Integer> {
  @Mixin GlobalOptions global;
  @ParentCommand KnifeCommand parent;

  public record VersionInfo(
      String version, String dcm4cheVersion, String javaVersion, String os, String arch,
      String description) {}

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err(), parent.stop());
    return Runner.execute(ctx, "version", c -> CommandResult.success("version", info()),
        new VersionTextView());
  }

  static VersionInfo info() {
    Properties p = new Properties();
    try (InputStream in = VersionCommand.class.getResourceAsStream("/io/dcmknife/cli/build.properties")) {
      if (in != null) p.load(in);
    } catch (IOException ignored) {
      // 取不到构建信息时使用默认值
    }
    String dcm4che = Implementation.class.getPackage().getImplementationVersion();
    if (dcm4che == null) dcm4che = p.getProperty("dcm4che.version", "unknown");
    return new VersionInfo(p.getProperty("version", "unknown"), dcm4che,
        System.getProperty("java.version"), System.getProperty("os.name"),
        System.getProperty("os.arch"), "DICOM 对接调试工具");
  }
}
