package io.dcmknife.cli.commands;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.SchemaCatalog;
import io.dcmknife.cli.output.Json;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

@Command(name = "schema", mixinStandardHelpOptions = true,
    description = "输出命令的 JSON Schema，供脚本和 AI 调用方校验结果")
public final class SchemaCommand implements Callable<Integer> {
  private static final String NAME = "schema";

  @Mixin GlobalOptions global;
  @ParentCommand KnifeCommand parent;
  @Spec CommandSpec spec;

  @Parameters(arity = "0..2", paramLabel = "<命令> [<子命令>]",
      description = "命令名，如 find；可再给子命令，如 charset fix；输出 envelope 得到外层结构")
  List<String> path = new ArrayList<>();

  @Option(names = "--events",
      description = "输出 jsonl 模式的事件 schema（edit、anon、gen、charset fix 共用 batch）")
  boolean events;

  @Option(names = "--list", description = "列出所有可用的 schema")
  boolean list;

  /** {@code schema <命令>} 的结果：schema 原样放在 {@code schema} 字段。 */
  public record SchemaDocument(String name, String kind, String resource, JsonNode schema) {}

  /** {@code schema --list} 的结果。 */
  public record SchemaList(List<SchemaCatalog.Entry> schemas) {}

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err(), parent.stop());
    return Runner.execute(ctx, NAME, this::run, SchemaCommand::render);
  }

  private CommandResult run(CommandContext ctx) {
    if (list) {
      if (!path.isEmpty() || events) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--list 不能与命令名或 --events 同时使用");
      }
      List<List<String>> paths = new ArrayList<>();
      for (CommandLine cl : spec.root().subcommands().values()) {
        collectPaths(cl, List.of(cl.getCommandSpec().name()), paths);
      }
      return CommandResult.success(NAME, new SchemaList(SchemaCatalog.list(paths)));
    }
    if (path.isEmpty()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请给出命令名，或使用 --list")
          .withHint("例如 dcmknife schema find；dcmknife schema --list 列出所有 schema");
    }
    String command = path.getFirst();
    if (path.size() > 1) {
      checkSubcommand();
    }
    String kind;
    String name;
    String resource;
    if (events) {
      kind = "events";
      name = SchemaCatalog.eventsName(path);
      resource = SchemaCatalog.eventsResource(name);
    } else {
      kind = command.equals(SchemaCatalog.ENVELOPE) ? "envelope" : "result";
      name = command;
      resource = SchemaCatalog.resultResource(command);
    }
    JsonNode schema = SchemaCatalog.load(resource).orElseThrow(() -> notFound(kind));
    return CommandResult.success(NAME, new SchemaDocument(name, kind, resource, schema));
  }

  private static void collectPaths(CommandLine cl, List<String> path, List<List<String>> out) {
    out.add(path);
    for (CommandLine sub : cl.getSubcommands().values()) {
      List<String> subPath = new ArrayList<>(path);
      subPath.add(sub.getCommandSpec().name());
      collectPaths(sub, subPath, out);
    }
  }

  /** 给了子命令时，必须是命令树中真实存在的路径。 */
  private void checkSubcommand() {
    CommandLine top = spec.root().subcommands().get(path.get(0));
    if (top == null || !top.getSubcommands().containsKey(path.get(1))) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "没有命令 " + String.join(" ", path))
          .withHint("dcmknife capabilities 查看所有命令和子命令；dcmknife schema --list 查看所有可用的 schema");
    }
  }

  private KnifeException notFound(String kind) {
    boolean eventsKind = kind.equals("events");
    String shown = String.join(" ", path);
    String what = eventsKind ? "命令 " + shown + " 没有事件 schema" : "没有名为 " + shown + " 的 schema";
    String hint = eventsKind
        ? "只有长任务命令有事件流；dcmknife schema --list 查看所有可用的 schema"
        : "dcmknife schema --list 查看所有可用的 schema；batch 只有事件 schema，请加 --events";
    return new KnifeException(ErrorCode.INVALID_ARGUMENT, what).withHint(hint);
  }

  static void render(CommandResult r, PrintStream out) {
    Object result = r.result();
    if (result instanceof SchemaList l) {
      for (var e : l.schemas()) {
        out.printf("%-14s %-9s %s%s%n", e.name(), e.kind(), e.resource(),
            e.commands().isEmpty() ? "" : "  （" + String.join("、", e.commands()) + "）");
      }
    } else if (result instanceof SchemaDocument d) {
      try {
        out.println(Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(d.schema()));
      } catch (JsonProcessingException e) {
        throw new IllegalStateException(e);
      }
    }
  }
}
