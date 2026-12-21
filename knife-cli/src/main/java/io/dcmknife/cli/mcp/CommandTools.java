package io.dcmknife.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Main;
import io.dcmknife.cli.SchemaCatalog;
import io.dcmknife.cli.output.Format;
import io.dcmknife.cli.output.OutputWriter;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import picocli.CommandLine;
import picocli.CommandLine.Model.ArgSpec;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;
import picocli.CommandLine.Model.PositionalParamSpec;

/**
 * 把 dcmknife 的叶子命令作为 MCP 工具：清单由 picocli 命令模型生成（与 capabilities 同源），调用时把参数还原成
 * 命令行参数，追加 {@code --format json --home <home>}，在进程内执行 {@link Main#run}。
 */
public class CommandTools implements McpTools {
  /** 不作为工具提供的命令（命令路径用下划线连接）。scp 的各个服务由后台服务工具提供。 */
  static final Set<String> EXCLUDED = Set.of("ui", "mcp", "scp_store", "scp_mwl", "scp_qr", "scp_hl7");

  /** 不暴露给工具的选项（去掉前导 - 后的名字）。 */
  static final Set<String> HIDDEN_OPTIONS =
      Set.of("format", "home", "verbose", "no-color", "help", "version", "confirm-production", "yes");

  /** 位置参数按 paramLabel 命名；属性名只用 ASCII，未列出的用 arg<序号>。 */
  private static final Map<String, String> POSITIONAL_NAMES = Map.of(
      "<节点>", "node",
      "<节点名>", "name",
      "<文件或目录>", "paths",
      "<文件>", "paths",
      "<节点名|主机:端口>", "target",
      "<AE@主机:端口>", "address",
      "<命令> [<子命令>]", "command");

  /** 参数的取值形式。 */
  enum Kind { BOOLEAN, STRING, ARRAY }

  /**
   * 工具的一个参数。
   *
   * @param flag 选项的命令行名字（最长的那个）；位置参数为 null
   * @param index 位置参数的起始序号；选项为 -1
   */
  record Param(String property, String flag, int index, Kind kind, boolean required, String description,
      List<String> choices) {
    boolean positional() {
      return flag == null;
    }
  }

  /** 一个工具：名字、命令路径、参数和 tools/list 中的定义。 */
  record ToolSpec(String name, List<String> path, String description, List<Param> params) {
    String command() {
      return path.getFirst();
    }

    Param param(String property) {
      return params.stream().filter(p -> p.property().equals(property)).findFirst().orElse(null);
    }
  }

  private static final String CONFIRM_FLAG = "--confirm-production ";

  protected final Path home;
  protected final PrintStream diagnostics;
  protected final Guards guards;
  protected final boolean allowPhi;
  private final Map<String, ToolSpec> specs = new LinkedHashMap<>();
  private final Map<String, ObjectNode> outputSchemas = new LinkedHashMap<>();
  private final BackgroundServices background;

  /**
   * @param home 便携目录，每次调用以 {@code --home} 传给命令
   * @param diagnostics 命令的 stderr 写到这里（不返回给模型）
   */
  public CommandTools(Path home, PrintStream diagnostics) {
    this(home, List.of(), diagnostics);
  }

  /** @param roots 文件参数允许的根目录；{@code <home>/data} 总是允许 */
  public CommandTools(Path home, List<Path> roots, PrintStream diagnostics) {
    this(home, roots, false, diagnostics);
  }

  /** @param allowPhi 为真时不遮蔽患者身份信息（只能由人在启动时设置） */
  public CommandTools(Path home, List<Path> roots, boolean allowPhi, PrintStream diagnostics) {
    this.allowPhi = allowPhi;
    this.home = home.toAbsolutePath().normalize();
    this.diagnostics = diagnostics;
    this.guards = new Guards(this.home, roots);
    for (ToolSpec spec : allSpecs()) {
      if (!EXCLUDED.contains(spec.name())) {
        specs.put(spec.name(), spec);
      }
    }
    this.background = new BackgroundServices(this);
  }

  @Override
  public List<ObjectNode> list() {
    List<ObjectNode> tools = new ArrayList<>();
    for (ToolSpec spec : specs.values()) {
      tools.add(definition(spec, spec.name()));
    }
    tools.addAll(background.list());
    return tools;
  }

  /** 后台服务的 status 和 stop 只访问后台服务表，不必排在前台命令之后。 */
  @Override
  public boolean concurrent(String name) {
    return !specs.containsKey(name) && name.matches("scp_(store|mwl|qr|hl7)_(status|stop)");
  }

  /** 停止全部后台服务。 */
  @Override
  public void close() {
    background.closeAll();
  }

  @Override
  public ToolResult call(String name, JsonNode arguments, CallContext ctx) {
    ToolSpec spec = specs.get(name);
    if (spec == null) {
      return background.call(name, arguments)
          .orElseThrow(() -> new McpError(McpError.INVALID_PARAMS, "未知工具：" + name));
    }
    // 带 progressToken 时以 jsonl 执行，把逐行事件转成进度通知（只对 json 与 jsonl 结果相同的命令）
    ProgressRelay relay = ctx.progress().enabled() && PROGRESS_COMMANDS.contains(spec.name())
        ? new ProgressRelay(ctx.progress()) : null;
    List<String> argv;
    try {
      argv = argv(spec, arguments, relay == null ? "json" : "jsonl");
    } catch (InvalidArgument e) {
      return result(failure(spec.command(), e.getMessage()));
    }
    Optional<String> denied = guards.check(spec, arguments);
    if (denied.isPresent()) {
      return result(failure(spec.command(), denied.get()));
    }
    ObjectNode envelope = execute(argv, ctx.stop(), relay);
    if ("CONFIRMATION_REQUIRED".equals(envelope.at("/error/code").asText())) {
      envelope = confirmProduction(spec, arguments, argv, envelope, ctx, relay);
    }
    return result(envelope);
  }

  /**
   * 命令因生产节点要求确认时：客户端支持 elicitation 则向人发出确认请求，接受后加上
   * {@code --confirm-production <节点名>} 重新执行一次；否则返回原错误（不支持时补充说明）。
   */
  private ObjectNode confirmProduction(ToolSpec spec, JsonNode arguments, List<String> argv, ObjectNode envelope,
      CallContext ctx, ProgressRelay relay) {
    ObjectNode error = (ObjectNode) envelope.get("error");
    String message = error.path("message").asText();
    int at = message.lastIndexOf(CONFIRM_FLAG);
    if (at < 0) {
      return envelope;
    }
    // ProductionGuard 的消息以 --confirm-production <节点名> 结尾；节点名可以以空白结尾，原样取出，不能 strip
    String node = message.substring(at + CONFIRM_FLAG.length());
    if (!ctx.elicitation().supported()) {
      error.put("message", message + "。当前 MCP 客户端不支持确认请求：向生产节点发送需要由人在命令行中执行，并加上 "
          + CONFIRM_FLAG + node);
      return envelope;
    }
    String question = confirmationMessage(node, address(node), spec.path(), arguments);
    ObjectNode schema = JsonRpc.NODES.objectNode().put("type", "object");
    schema.putObject("properties").putObject("confirm").put("type", "boolean")
        .put("title", "确认向生产节点 " + node + " 执行")
        .put("description", "选择确认后，本次操作会以 --confirm-production " + node + " 执行一次");
    schema.putArray("required").add("confirm");
    JsonNode answer = ctx.elicitation().ask(question, schema);
    if (!"accept".equals(answer.path("action").asText()) || !answer.at("/content/confirm").asBoolean(false)) {
      return envelope;
    }
    List<String> confirmed = new ArrayList<>(argv);
    confirmed.add(spec.path().size(), "--confirm-production=" + node);
    return execute(confirmed, ctx.stop(), relay);
  }

  static final String AGENT_ARGUMENTS_LABEL = "以下为 Agent 提供的参数，仅供核对：";

  /**
   * 生产确认请求的文字。节点名和地址来自配置、操作来自工具名，由服务端写在前面；Agent 提供的参数放在单独标明的一节，
   * 每个参数一行，键和值按 JSON 写出并转义换行等字符，Agent 不能借参数伪造新的段落或说明。
   */
  static String confirmationMessage(String node, String address, List<String> path, JsonNode arguments) {
    StringBuilder b = new StringBuilder("dcmknife 请求向生产节点「").append(node).append("」").append(address)
        .append(" 执行 ").append(String.join(" ", path)).append("。请核对节点和操作后确认。\n\n")
        .append(AGENT_ARGUMENTS_LABEL);
    if (arguments.isEmpty()) {
      b.append("\n- （无）");
    }
    for (var it = arguments.fields(); it.hasNext(); ) {
      var e = it.next();
      b.append("\n- ").append(flat(e.getKey())).append(": ").append(flat(e.getValue().toString()));
    }
    return b.toString();
  }

  /** 把控制字符和 Unicode 行、段分隔符写成 \\uXXXX，结果只占一行。 */
  private static String flat(String s) {
    StringBuilder b = new StringBuilder(s.length());
    s.codePoints().forEach(c -> {
      int type = Character.getType(c);
      if (Character.isISOControl(c) || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
        b.append(String.format("\\u%04X", c));
      } else {
        b.appendCodePoint(c);
      }
    });
    return b.toString();
  }

  /** 支持进度通知的命令：它们的 jsonl 最后一行与 --format json 的结果相同。 */
  static final Set<String> PROGRESS_COMMANDS = Set.of("store", "edit", "anon", "gen", "transcode", "charset_fix", "get");

  private static final Set<String> FILE_EVENTS =
      Set.of("file_result", "file_done", "file_skipped", "file_error", "file_stored", "store_failed");

  /** 把命令的 jsonl 事件转成单调递增的进度：每个文件事件加一，progress 事件给出总数。 */
  static final class ProgressRelay implements java.util.function.Consumer<String> {
    private final CallContext.Progress progress;
    private long count;
    private Double total;
    private double last;

    ProgressRelay(CallContext.Progress progress) {
      this.progress = progress;
    }

    @Override
    public void accept(String line) {
      JsonNode e;
      try {
        e = JsonRpc.MAPPER.readTree(line);
      } catch (IOException ex) {
        return;
      }
      String event = e.path("event").asText();
      if ("progress".equals(event)) {
        count = Math.max(count, e.path("done").asLong());
        if (e.hasNonNull("total")) {
          total = e.path("total").asDouble();
        }
      } else if (FILE_EVENTS.contains(event)) {
        count++;
      } else {
        return;
      }
      if (count > last) {
        last = count;
        progress.report(count, total, total == null ? "已处理 " + count + " 个" : "已处理 " + count + "/"
            + total.longValue() + " 个");
      }
    }
  }

  private String address(String name) {
    try {
      return new io.dcmknife.core.config.NodeStore(io.dcmknife.core.config.AppPaths.resolve(home, null)).find(name)
          .map(n -> "（" + n.aet() + "@" + n.host() + ":" + n.port() + "）").orElse("");
    } catch (RuntimeException e) {
      return "";
    }
  }

  /** 由命令外层结构得到工具结果：{@code ok:false} 时 isError 为真；未开启 --allow-phi 时遮蔽患者身份信息。 */
  protected ToolResult result(ObjectNode envelope) {
    ObjectNode meta = null;
    if (!allowPhi && PhiMasker.mask(envelope)) {
      meta = maskedMeta();
    }
    return new ToolResult(envelope, !envelope.path("ok").asBoolean(false), meta);
  }

  static ObjectNode maskedMeta() {
    return JsonRpc.NODES.objectNode().put("dcmknife/masked", true);
  }

  /** tools/list 中的定义。 */
  ObjectNode definition(ToolSpec spec, String name) {
    ObjectNode tool = JsonRpc.NODES.objectNode().put("name", name).put("description", spec.description());
    tool.set("inputSchema", inputSchema(spec));
    tool.set("outputSchema", outputSchema(spec.command()));
    return tool;
  }

  static ObjectNode inputSchema(ToolSpec spec) {
    ObjectNode schema = JsonRpc.NODES.objectNode().put("type", "object");
    ObjectNode props = schema.putObject("properties");
    ArrayNode required = JsonRpc.NODES.arrayNode();
    for (Param p : spec.params()) {
      ObjectNode prop = props.putObject(p.property());
      switch (p.kind()) {
        case BOOLEAN -> prop.put("type", "boolean");
        case ARRAY -> {
          prop.put("type", "array");
          ObjectNode items = prop.putObject("items").put("type", "string");
          choices(items, p);
        }
        case STRING -> {
          prop.put("type", "string");
          choices(prop, p);
        }
      }
      if (!p.description().isEmpty()) {
        prop.put("description", p.description());
      }
      if (p.required()) {
        required.add(p.property());
      }
    }
    if (!required.isEmpty()) {
      schema.set("required", required);
    }
    schema.put("additionalProperties", false);
    return schema;
  }

  private static void choices(ObjectNode node, Param p) {
    if (!p.choices().isEmpty()) {
      ArrayNode e = node.putArray("enum");
      p.choices().forEach(e::add);
    }
  }

  /** 外层结构 schema，其中 result 换成该命令的 result schema（其 $defs 改名并入外层，引用随之改写）。 */
  ObjectNode outputSchema(String command) {
    return outputSchemas.computeIfAbsent(command, c -> {
      ObjectNode env = (ObjectNode) SchemaCatalog.load(SchemaCatalog.resultResource(SchemaCatalog.ENVELOPE))
          .orElseThrow().deepCopy();
      env.remove("$schema");
      SchemaCatalog.load(SchemaCatalog.resultResource(c)).ifPresent(loaded -> {
        ObjectNode result = (ObjectNode) loaded.deepCopy();
        result.remove("$schema");
        rewriteRefs(result);
        JsonNode defs = result.remove("$defs");
        if (defs != null) {
          ObjectNode envDefs = env.with("$defs");
          defs.fields().forEachRemaining(f -> envDefs.set("result_" + f.getKey(), f.getValue()));
        }
        ((ObjectNode) env.get("properties")).set("result", result);
      });
      return env;
    });
  }

  private static void rewriteRefs(JsonNode node) {
    if (node instanceof ObjectNode obj) {
      JsonNode ref = obj.get("$ref");
      if (ref != null && ref.isTextual() && ref.asText().startsWith("#/$defs/")) {
        obj.put("$ref", "#/$defs/result_" + ref.asText().substring("#/$defs/".length()));
      }
      obj.elements().forEachRemaining(CommandTools::rewriteRefs);
    } else if (node instanceof ArrayNode arr) {
      arr.elements().forEachRemaining(CommandTools::rewriteRefs);
    }
  }

  /** 参数不合法（未知参数、类型不对）。 */
  static final class InvalidArgument extends RuntimeException {
    InvalidArgument(String message) {
      super(message);
    }
  }

  /**
   * 还原命令行参数：命令路径、选项（{@code --名字=值}，可重复的逐项重复，布尔为真只加开关）、
   * {@code --format json --home <home>}，最后在 {@code --} 之后放位置参数，避免值被当成选项。
   */
  List<String> argv(ToolSpec spec, JsonNode arguments) {
    return argv(spec, arguments, "json");
  }

  List<String> argv(ToolSpec spec, JsonNode arguments, String format) {
    List<String> argv = new ArrayList<>(spec.path());
    List<String> positionals = new ArrayList<>();
    Iterator<String> names = arguments.fieldNames();
    while (names.hasNext()) {
      String n = names.next();
      if (spec.param(n) == null) {
        throw new InvalidArgument("工具 " + spec.name() + " 没有参数 " + n);
      }
    }
    List<Param> ordered = new ArrayList<>(spec.params());
    ordered.sort(Comparator.comparingInt(Param::index));
    for (Param p : ordered) {
      JsonNode v = arguments.get(p.property());
      if (v == null || v.isNull()) {
        continue;
      }
      List<String> values = values(p, v);
      if (p.positional()) {
        positionals.addAll(values);
      } else if (p.kind() == Kind.BOOLEAN) {
        if (Boolean.parseBoolean(values.getFirst())) {
          argv.add(p.flag());
        }
      } else {
        for (String value : values) {
          argv.add(p.flag() + "=" + value);
        }
      }
    }
    argv.add("--format");
    argv.add(format);
    argv.add("--home");
    argv.add(home.toString());
    if (!positionals.isEmpty()) {
      argv.add("--");
      argv.addAll(positionals);
    }
    return argv;
  }

  private static List<String> values(Param p, JsonNode v) {
    if (v.isArray()) {
      if (p.kind() != Kind.ARRAY) {
        throw new InvalidArgument("参数 " + p.property() + " 不接受数组");
      }
      List<String> out = new ArrayList<>();
      for (JsonNode item : v) {
        out.add(scalar(p, item));
      }
      return out;
    }
    if (p.kind() == Kind.BOOLEAN && !v.isBoolean() && !"true".equals(v.asText()) && !"false".equals(v.asText())) {
      throw new InvalidArgument("参数 " + p.property() + " 须为布尔值");
    }
    return List.of(scalar(p, v));
  }

  private static String scalar(Param p, JsonNode v) {
    if (!v.isValueNode() || v.isNull()) {
      throw new InvalidArgument("参数 " + p.property() + " 须为字符串");
    }
    return v.asText();
  }

  /** 在进程内执行命令，返回 stdout 中的外层结构（jsonl 时为最后一行）。 */
  ObjectNode execute(List<String> argv, StopSignal stop) {
    return execute(argv, stop, null);
  }

  /** @param lines 每写出一整行 stdout 时回调（用于把 jsonl 事件转成进度），可为 null */
  ObjectNode execute(List<String> argv, StopSignal stop, java.util.function.Consumer<String> lines) {
    var buffer = new LineBuffer(lines);
    try (var out = new PrintStream(buffer, true, StandardCharsets.UTF_8);
        var err = new PrintStream(new NonClosing(diagnostics), true, StandardCharsets.UTF_8)) {
      Main.run(argv.toArray(String[]::new), out, err, stop);
    }
    String text = buffer.text().strip();
    int last = text.lastIndexOf('\n');
    String json = last < 0 ? text : text.substring(last + 1).strip();
    try {
      JsonNode node = JsonRpc.MAPPER.readTree(json);
      if (node instanceof ObjectNode obj) {
        obj.remove("event");
        return obj;
      }
    } catch (IOException e) {
      // 落到下面的错误
    }
    throw new McpError(McpError.INTERNAL_ERROR, "命令没有输出 JSON 结果：" + String.join(" ", argv));
  }

  /** 与命令行参数错误相同形式的 INVALID_ARGUMENT 外层结构。 */
  static ObjectNode failure(String command, String detail) {
    return failure(command, ErrorCode.INVALID_ARGUMENT, detail);
  }

  static ObjectNode failure(String command, ErrorCode code, String detail) {
    var bytes = new ByteArrayOutputStream();
    try (var out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      new OutputWriter(Format.JSON, out, new PrintStream(OutputStream.nullOutputStream()))
          .write(CommandResult.failure(command, code.toError(detail), null), null);
    }
    try {
      return (ObjectNode) JsonRpc.MAPPER.readTree(bytes.toString(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** 文件参数允许的根目录（真实路径）。 */
  public List<Path> roots() {
    return guards.roots();
  }

  ToolSpec spec(String name) {
    return specs.get(name);
  }

  /** 由 picocli 模型生成全部叶子命令的工具定义（未排除）。 */
  static List<ToolSpec> allSpecs() {
    var nul = new PrintStream(OutputStream.nullOutputStream());
    CommandLine root = new CommandLine(new KnifeCommand(nul, nul));
    List<ToolSpec> out = new ArrayList<>();
    for (CommandLine sub : root.getSubcommands().values()) {
      collect(sub.getCommandSpec(), List.of(sub.getCommandName()), out);
    }
    return out;
  }

  private static void collect(CommandSpec spec, List<String> path, List<ToolSpec> out) {
    if (!spec.subcommands().isEmpty()) {
      for (CommandLine sub : spec.subcommands().values()) {
        List<String> p = new ArrayList<>(path);
        p.add(sub.getCommandName());
        collect(sub.getCommandSpec(), p, out);
      }
      return;
    }
    List<Param> params = new ArrayList<>();
    var seen = new LinkedHashSet<String>();
    for (OptionSpec o : spec.options()) {
      String flag = longest(o.names());
      String bare = flag.replaceFirst("^-+", "");
      if (o.hidden() || o.usageHelp() || o.versionHelp() || HIDDEN_OPTIONS.contains(bare) || !seen.add(bare)) {
        continue;
      }
      Kind kind = o.arity().max() == 0 ? Kind.BOOLEAN : o.isMultiValue() ? Kind.ARRAY : Kind.STRING;
      params.add(new Param(bare.replace('-', '_'), flag, -1, kind, o.required(), description(o),
          choices(o)));
    }
    for (PositionalParamSpec p : spec.positionalParameters()) {
      if (p.hidden()) {
        continue;
      }
      int index = p.index().min();
      String name = POSITIONAL_NAMES.getOrDefault(p.paramLabel(), "arg" + index);
      Kind kind = p.isMultiValue() ? Kind.ARRAY : Kind.STRING;
      params.add(new Param(name, null, index, kind, p.required(), description(p), choices(p)));
    }
    String description = String.join(" ", spec.usageMessage().description());
    out.add(new ToolSpec(String.join("_", path), List.copyOf(path), description, List.copyOf(params)));
  }

  private static String longest(String[] names) {
    String best = names[0];
    for (String n : names) {
      if (n.length() > best.length()) {
        best = n;
      }
    }
    return best;
  }

  private static String description(ArgSpec a) {
    return String.join(" ", a.description());
  }

  private static List<String> choices(ArgSpec a) {
    List<String> out = new ArrayList<>();
    Iterable<String> candidates = a.completionCandidates();
    if (candidates != null) {
      candidates.forEach(out::add);
    }
    return out;
  }

  /**
   * 按行收集输出，可选地对每个完整行回调。有回调时（后台服务、进度）只保留最后一个非空行和未结束的行，
   * 不累积全部输出：后台服务可能运行数小时。
   */
  static final class LineBuffer extends OutputStream {
    private final ByteArrayOutputStream all = new ByteArrayOutputStream();
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final java.util.function.Consumer<String> lines;
    private String lastLine = "";

    LineBuffer(java.util.function.Consumer<String> lines) {
      this.lines = lines;
    }

    @Override
    public synchronized void write(int b) {
      if (lines == null) {
        all.write(b);
        return;
      }
      if (b == '\n') {
        String s = line.toString(StandardCharsets.UTF_8).strip();
        line.reset();
        if (!s.isEmpty()) {
          lastLine = s;
          lines.accept(s);
        }
      } else {
        line.write(b);
      }
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
      if (lines == null) {
        all.write(b, off, len);
        return;
      }
      for (int i = off; i < off + len; i++) {
        write(b[i]);
      }
    }

    /** 无回调时为全部输出；有回调时为最后一个非空行加上未结束的行。 */
    synchronized String text() {
      if (lines == null) {
        return all.toString(StandardCharsets.UTF_8);
      }
      return lastLine + "\n" + line.toString(StandardCharsets.UTF_8);
    }
  }

  /** 包装诊断输出流，关闭时不关闭底层流。 */
  private static final class NonClosing extends OutputStream {
    private final OutputStream target;

    NonClosing(OutputStream target) {
      this.target = target;
    }

    @Override
    public void write(int b) throws IOException {
      target.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      target.write(b, off, len);
    }

    @Override
    public void flush() throws IOException {
      target.flush();
    }
  }
}
