package io.dcmknife.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import io.dcmknife.cli.mcp.CommandTools.ToolSpec;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scu.JobStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * MCP 工具调用前的检查：文件参数必须在允许的根目录之下；生产节点不能经 MCP 删除、覆盖或新增同名节点；
 * 位置参数不能以 @ 开头（picocli 会把它当作参数文件读取）。检查不通过时返回错误信息，命令不执行。
 */
final class Guards {
  /** 工具 → 表示文件或目录的参数。逐个核对命令类：输入、输出目录、映射表、模板文件、SCP 的目录和数据文件。 */
  static final Map<String, Set<String>> PATH_PARAMS = Map.ofEntries(
      Map.entry("dump", Set.of("paths")),
      Map.entry("charset_check", Set.of("paths")),
      Map.entry("charset_fix", Set.of("paths", "output")),
      Map.entry("edit", Set.of("paths", "output")),
      Map.entry("anon", Set.of("paths", "output", "mapping")),
      Map.entry("gen", Set.of("output", "template")),
      Map.entry("transcode", Set.of("paths", "output")),
      Map.entry("store", Set.of("paths")),
      Map.entry("commit", Set.of("paths")),
      Map.entry("mpps", Set.of("paths")),
      Map.entry("hl7_dump", Set.of("paths")),
      Map.entry("hl7_send", Set.of("paths")),
      Map.entry("get", Set.of("output")),
      Map.entry("scp_store", Set.of("dir")),
      Map.entry("scp_mwl", Set.of("data", "mpps_dir")),
      Map.entry("scp_qr", Set.of("dir")),
      Map.entry("scp_hl7", Set.of("dir")));

  private final Path home;
  private final List<Path> roots;

  /**
   * @param roots 允许的根目录；{@code <home>/data} 总是允许（get、scp_store 等默认输出到其下），给出的目录在它之前。
   *     {@code <home>/data} 不存在时与其他不存在的路径一样，按最近存在的上级的真实路径计算
   */
  Guards(Path home, List<Path> roots) {
    this.home = home;
    List<Path> given = new ArrayList<>(roots);
    given.add(AppPaths.resolve(home, null).data());
    List<Path> real = new ArrayList<>();
    for (Path r : given) {
      Path p = realPath(r);
      if (!real.contains(p)) {
        real.add(p);
      }
    }
    this.roots = List.copyOf(real);
  }

  List<Path> roots() {
    return roots;
  }

  static Set<String> pathParams(String tool) {
    return PATH_PARAMS.getOrDefault(tool, Set.of());
  }

  /** 返回不通过的原因，通过时为空。 */
  Optional<String> check(ToolSpec spec, JsonNode arguments) {
    for (CommandTools.Param p : spec.params()) {
      JsonNode v = arguments.get(p.property());
      if (p.positional() && v != null) {
        for (JsonNode item : v.isArray() ? v : List.of(v)) {
          if (item.isTextual() && item.asText().startsWith("@")) {
            return Optional.of("参数 " + p.property() + " 不能以 @ 开头");
          }
        }
      }
    }
    for (String property : pathParams(spec.name())) {
      JsonNode v = arguments.get(property);
      if (v == null || v.isNull()) {
        continue;
      }
      for (JsonNode item : v.isArray() ? v : List.of(v)) {
        String value = item.asText();
        if (property.equals("template") && value.startsWith("builtin:")) {
          continue;
        }
        Optional<String> outside = outsideRoots(value);
        if (outside.isPresent()) {
          return outside;
        }
      }
    }
    if (spec.name().equals("store") && arguments.hasNonNull("resume")) {
      Optional<String> r = checkJobInputs(arguments.get("resume").asText());
      if (r.isPresent()) {
        return r;
      }
    }
    return checkNodes(spec.name(), arguments);
  }

  private Optional<String> checkJobInputs(String jobId) {
    List<Path> inputs;
    try (var jobs = new JobStore(AppPaths.resolve(home, null))) {
      inputs = jobs.load(jobId).inputs();
    } catch (KnifeException e) {
      return Optional.empty(); // 任务不存在等错误由命令本身报告
    }
    for (Path p : inputs) {
      Optional<String> outside = outsideRoots(p.toString());
      if (outside.isPresent()) {
        return Optional.of("续传任务 " + jobId + " 的文件不在允许的目录中：" + p + "；允许的目录：" + rootList());
      }
    }
    return Optional.empty();
  }

  /**
   * 按系统的解析方式（先解析符号链接再处理 ..）和按文本规范化（先去掉 ..）各算一次真实路径，两者都要在允许的根之下：
   * 系统打开文件用前者，命令内部可能按文本处理路径（例如 {@code normalize()} 后再拼接）。
   */
  private Optional<String> outsideRoots(String value) {
    List<Path> candidates;
    try {
      Path p = Path.of(value);
      candidates = List.of(realPath(p), realPath(p.toAbsolutePath().normalize()));
    } catch (InvalidPathException | KnifeException e) {
      return Optional.of("无效的路径：" + value);
    }
    for (Path real : candidates) {
      if (roots.stream().noneMatch(real::startsWith)) {
        return Optional.of("路径 " + value + " 不在允许的目录中；允许的目录：" + rootList()
            + "（启动 dcmknife mcp 时用 --root 指定）");
      }
    }
    return Optional.empty();
  }

  private String rootList() {
    return String.join("、", roots.stream().map(Path::toString).toList());
  }

  /**
   * 真实路径，与系统打开路径时的解析一致：先不做文本规范化，找出最长的存在的前缀（POSIX 上 {@code link/..} 是链接目标的
   * 上级，由系统解析），取其 {@code toRealPath()}（解析符号链接、Windows 短路径和大小写），再接上其余不存在的部分。
   * 其余部分中没有符号链接，其中的 .. 按文本处理即可（从真实前缀往上退）。前缀用不跟随链接的方式判断存在，
   * 指向不存在目标的符号链接因此 {@code toRealPath()} 失败而不被当作普通的不存在路径（写入它会在链接目标处创建文件）。
   *
   * @throws KnifeException 无法解析时（例如悬空的符号链接）
   */
  static Path realPath(Path p) {
    Path abs = p.toAbsolutePath();
    Path existing = abs;
    while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
      existing = existing.getParent();
    }
    if (existing == null) {
      return abs.normalize();
    }
    try {
      Path real = existing.toRealPath();
      return real.resolve(existing.relativize(abs)).normalize();
    } catch (IOException e) {
      throw new KnifeException(io.dcmknife.core.result.ErrorCode.IO_ERROR, "无法解析路径 " + p);
    }
  }

  private Optional<String> checkNodes(String tool, JsonNode arguments) {
    if (!tool.equals("node_rm") && !tool.equals("node_add")) {
      return Optional.empty();
    }
    String name = arguments.path("name").asText("");
    List<Node> nodes;
    try {
      nodes = new NodeStore(AppPaths.resolve(home, null)).list();
    } catch (KnifeException e) {
      return Optional.empty(); // 配置读不出来时由命令本身报告
    }
    String key = name.strip().toLowerCase(Locale.ROOT);
    for (Node n : nodes) {
      if (n.production() && n.name().strip().toLowerCase(Locale.ROOT).equals(key)) {
        String action = tool.equals("node_rm") ? "删除" : "覆盖或新增同名的";
        return Optional.of("不能通过 MCP " + action + "生产节点 " + n.name()
            + "；生产节点只能由人在命令行中修改");
      }
    }
    return Optional.empty();
  }
}
