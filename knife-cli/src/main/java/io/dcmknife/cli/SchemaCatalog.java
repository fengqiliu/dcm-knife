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

  /** 共用事件 schema 的命令：edit、anon 与 charset fix 的事件都是 batch。 */
  private static final Map<String, String> EVENTS_ALIASES = Map.of("edit", "batch", "anon", "batch");

  /** 除 {@link #EVENTS_ALIASES} 外，共用某个事件 schema 的子命令（仅用于说明）。 */
  private static final Map<String, List<String>> EXTRA_EVENT_USERS = Map.of("batch", List.of("charset fix"));

  private SchemaCatalog() {}

  /** 一个可用的 schema。{@code commands} 是使用它的命令。 */
  public record Entry(String name, String kind, String resource, List<String> commands) {}

  public static String resultResource(String name) {
    return name.equals(ENVELOPE) ? "envelope.schema.json" : name + ".result.schema.json";
  }

  /** 命令的事件 schema 名字（edit、anon 共用 batch）。 */
  public static String eventsName(String command) {
    return EVENTS_ALIASES.getOrDefault(command, command);
  }

  public static String eventsResource(String eventsName) {
    return eventsName + ".events.schema.json";
  }

  public static boolean exists(String resource) {
    return SchemaCatalog.class.getResource("/schemas/" + resource) != null;
  }

  /** 命令是否有事件流（有事件 schema 即视为支持 jsonl 事件）。 */
  public static boolean hasEvents(String command) {
    return exists(eventsResource(eventsName(command)));
  }

  /** 读取 schema 文件，找不到时返回空。 */
  public static Optional<JsonNode> load(String resource) {
    try (InputStream in = SchemaCatalog.class.getResourceAsStream("/schemas/" + resource)) {
      return in == null ? Optional.empty() : Optional.of(Json.MAPPER.readTree(in));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** 列出外层 schema，以及每个命令的结果 schema 与事件 schema。 */
  public static List<Entry> list(List<String> commandNames) {
    List<Entry> entries = new ArrayList<>();
    entries.add(new Entry(ENVELOPE, "envelope", resultResource(ENVELOPE), List.of()));
    for (String c : commandNames) {
      if (exists(resultResource(c))) {
        entries.add(new Entry(c, "result", resultResource(c), List.of(c)));
      }
    }
    Map<String, List<String>> events = new LinkedHashMap<>();
    for (String c : commandNames) {
      String name = eventsName(c);
      if (exists(eventsResource(name))) {
        events.computeIfAbsent(name, k -> new ArrayList<>()).add(c);
      }
    }
    events.forEach((name, users) -> {
      List<String> all = new ArrayList<>(users);
      all.addAll(EXTRA_EVENT_USERS.getOrDefault(name, List.of()));
      entries.add(new Entry(name, "events", eventsResource(name), all));
    });
    return entries;
  }
}
