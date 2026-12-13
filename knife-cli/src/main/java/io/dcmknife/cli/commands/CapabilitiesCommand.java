package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.SchemaCatalog;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.WarningCodes;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;
import picocli.CommandLine.Model.PositionalParamSpec;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/** 机器可读的能力清单：命令、选项、错误码、警告码、退出码，全部从 picocli 模型和枚举生成。 */
@Command(name = "capabilities", mixinStandardHelpOptions = true,
    description = "输出本工具的全部命令、选项、错误码和退出码（供脚本和 AI 调用方发现能力）")
public final class CapabilitiesCommand implements Callable<Integer> {
  private static final String NAME = "capabilities";

  @Mixin GlobalOptions global;
  @ParentCommand KnifeCommand parent;
  @Spec CommandSpec spec;

  public record OptionInfo(List<String> names, String description, boolean required, String arity,
      String defaultValue) {}

  public record PositionalInfo(String label, String description, boolean required, String arity, String index) {}

  public record CommandInfo(String name, String description, List<CommandInfo> subcommands,
      List<OptionInfo> options, List<PositionalInfo> positionals, List<String> formats) {}

  public record ErrorInfo(String code, int exitCode, String message, String hint) {}

  public record WarningInfo(String code, String message, String hint) {}

  public record Capabilities(String version, String schemaVersion, List<CommandInfo> commands,
      List<ErrorInfo> errorCodes, List<WarningInfo> warningCodes, Map<String, String> exitCodes) {}

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err(), parent.stop());
    return Runner.execute(ctx, NAME, c -> CommandResult.success(NAME, build()),
        CapabilitiesCommand::render);
  }

  private Capabilities build() {
    List<CommandInfo> commands = new ArrayList<>();
    for (CommandLine cl : spec.root().subcommands().values()) {
      CommandSpec s = cl.getCommandSpec();
      commands.add(describe(s, List.of(s.name())));
    }
    List<ErrorInfo> errors = Arrays.stream(ErrorCode.values())
        .map(e -> new ErrorInfo(e.name(), e.exitCode(), e.message(), e.hint())).toList();
    List<WarningInfo> warnings = Arrays.stream(WarningCodes.values())
        .map(w -> new WarningInfo(w.name(), w.message(), w.hint())).toList();
    Map<String, String> exitCodes = new LinkedHashMap<>();
    exitCodes.put("0", "成功");
    exitCodes.put("1", "DICOM 层失败");
    exitCodes.put("2", "参数或环境错误");
    exitCodes.put("3", "需要确认但未提供");
    return new Capabilities(VersionCommand.info().version(), CommandResult.SCHEMA, commands, errors, warnings,
        exitCodes);
  }

  /** 所有命令都接受 text、json；有事件 schema 的命令（路径）还输出逐行事件的 jsonl。 */
  private static List<String> formatsOf(List<String> path) {
    return SchemaCatalog.hasEvents(path) ? List.of("text", "json", "jsonl") : List.of("text", "json");
  }

  private static CommandInfo describe(CommandSpec s, List<String> path) {
    List<CommandInfo> subs = new ArrayList<>();
    for (CommandLine sub : s.subcommands().values()) {
      List<String> subPath = new ArrayList<>(path);
      subPath.add(sub.getCommandSpec().name());
      subs.add(describe(sub.getCommandSpec(), subPath));
    }
    var seen = new LinkedHashSet<List<String>>();
    List<OptionInfo> options = new ArrayList<>();
    for (OptionSpec o : s.options()) {
      List<String> names = List.of(o.names());
      if (o.hidden() || !seen.add(names)) {
        continue;
      }
      options.add(new OptionInfo(names, String.join(" ", o.description()), o.required(), o.arity().toString(),
          o.defaultValue()));
    }
    List<PositionalInfo> positionals = new ArrayList<>();
    for (PositionalParamSpec p : s.positionalParameters()) {
      if (p.hidden()) {
        continue;
      }
      positionals.add(new PositionalInfo(p.paramLabel(), String.join(" ", p.description()), p.required(),
          p.arity().toString(), p.index().toString()));
    }
    return new CommandInfo(s.name(), String.join(" ", s.usageMessage().description()), subs, options, positionals,
        formatsOf(path));
  }

  static void render(CommandResult r, PrintStream out) {
    var c = (Capabilities) r.result();
    out.println("dcmknife " + c.version() + "（输出格式 " + c.schemaVersion() + "）");
    out.println();
    out.println("命令：");
    for (CommandInfo cmd : c.commands()) {
      renderCommand(cmd, "  ", out);
    }
    out.println();
    out.println("退出码：");
    c.exitCodes().forEach((k, v) -> out.println("  " + k + "  " + v));
    out.println();
    out.println("错误码：");
    for (ErrorInfo e : c.errorCodes()) {
      out.println("  " + e.code() + "（退出码 " + e.exitCode() + "）  " + e.message() + "；" + e.hint());
    }
    out.println();
    out.println("警告码：");
    for (WarningInfo w : c.warningCodes()) {
      out.println("  " + w.code() + "  " + w.message());
    }
    out.println();
    out.println("加 --format json 得到完整的机器可读清单。");
  }

  private static void renderCommand(CommandInfo cmd, String indent, PrintStream out) {
    out.println(indent + cmd.name() + "  " + cmd.description() + "  [" + String.join("/", cmd.formats()) + "]");
    for (CommandInfo sub : cmd.subcommands()) {
      renderCommand(sub, indent + "  ", out);
    }
  }
}
