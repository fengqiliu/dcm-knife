package io.dcmknife.cli;

import com.fasterxml.jackson.databind.JsonNode;
import io.dcmknife.cli.output.Json;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** classpath 下 {@code schemas/} 的目录：哪些 schema 存在、命令对应哪个事件 schema。 */
public final class SchemaCatalog {
  /** 外层结构 schema 的名字。 */
  public static final String ENVELOPE = "envelope";

  /** 事件 schema 不叫命令名的命令（键是空格分隔的命令路径）：edit、anon、gen、transcode、charset fix 的事件都是 batch。 */
  private static final Map<String, String> EVENTS_ALIASES =
      Map.of("gen", "batch", "edit", "batch", "anon", "batch", "transcode", "batch", "charset fix", "batch");

  private SchemaCatalog() {}

  /** 一个可用的 schema。{@code commands} 是使用它的命令。 */
  public record Entry(String name, String kind, String resource, List<String> commands) {}

  public static String resultResource(String name) {
    return name.equals(ENVELOPE) ? "envelope.schema.json" : name + ".result.schema.json";
  }

  /** 命令路径（如 [charset, fix]）的事件 schema 名字：先查别名（edit、anon、gen、transcode、charset fix 为 batch），否则用顶层命令名。 */
  public static String eventsName(List<String> path) {
    return EVENTS_ALIASES.getOrDefault(String.join(" ", path), path.getFirst());
  }

  public static String eventsName(String command) {
    return eventsName(List.of(command));
  }

  public static String eventsResource(String eventsName) {
    return eventsName + ".events.schema.json";
  }

  public static boolean exists(String resource) {
    return SchemaCatalog.class.getResource("/schemas/" + resource) != null;
  }

  /** 命令路径是否有事件流（有事件 schema 即视为支持 jsonl 事件）。 */
  public static boolean hasEvents(List<String> path) {
    return exists(eventsResource(eventsName(path)));
  }

  /** 读取 schema 文件，找不到时返回空。 */
  public static Optional<JsonNode> load(String resource) {
    try (InputStream in = SchemaCatalog.class.getResourceAsStream("/schemas/" + resource)) {
      return in == null ? Optional.empty() : Optional.of(Json.MAPPER.readTree(in));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * 列出外层 schema，以及每个命令的结果 schema 与事件 schema。{@code commandPaths} 是命令树中的全部路径
   * （如 [scp]、[charset, fix]）；事件 schema 只列出顶层命令，以及事件 schema 与其顶层命令不同的子命令。
   */
  public static List<Entry> list(List<List<String>> commandPaths) {
    List<Entry> entries = new ArrayList<>();
    entries.add(new Entry(ENVELOPE, "envelope", resultResource(ENVELOPE), List.of()));
    for (List<String> p : commandPaths) {
      String c = p.getFirst();
      if (p.size() == 1 && exists(resultResource(c))) {
        entries.add(new Entry(c, "result", resultResource(c), List.of(c)));
      }
    }
    Map<String, List<String>> events = new LinkedHashMap<>();
    for (List<String> p : commandPaths) {
      String name = eventsName(p);
      if (exists(eventsResource(name)) && (p.size() == 1 || !name.equals(eventsName(p.getFirst())))) {
        events.computeIfAbsent(name, k -> new ArrayList<>()).add(String.join(" ", p));
      }
    }
    events.forEach((name, users) -> entries.add(new Entry(name, "events", eventsResource(name), users)));
    return entries;
  }
}
