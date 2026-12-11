package io.dcmknife.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 用 {@code schemas/} 下的 JSON Schema 校验 CLI 输出。 */
public final class ContractAssertions {

  private static final SchemaRegistry REGISTRY =
      SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
  private static final Map<String, Schema> CACHE = new ConcurrentHashMap<>();

  private ContractAssertions() {}

  /** 先校验外层结构，再用 {@code <command>.result.schema.json} 校验 result。 */
  public static void assertValid(String command, JsonNode envelope) {
    assertEnvelopeValid(envelope);
    check(command + ".result.schema.json", envelope.get("result"), envelope);
  }

  /** 只校验外层结构（用于失败结果等）。 */
  public static void assertEnvelopeValid(JsonNode envelope) {
    check("envelope.schema.json", envelope, envelope);
  }

  /** 用 {@code <command>.events.schema.json} 校验 jsonl 的事件行。 */
  public static void assertEventValid(String command, JsonNode line) {
    check(command + ".events.schema.json", line, line);
  }

  private static void check(String schemaFile, JsonNode node, JsonNode context) {
    if (node == null) {
      throw new AssertionError(schemaFile + "：要校验的节点不存在。完整输出：" + context);
    }
    List<Error> errors = schema(schemaFile).validate(node);
    if (!errors.isEmpty()) {
      throw new AssertionError(schemaFile + " 校验失败：" + errors + "\n输出：" + context);
    }
  }

  private static Schema schema(String file) {
    return CACHE.computeIfAbsent(
        file,
        f -> {
          String path = "/schemas/" + f;
          try (InputStream in = ContractAssertions.class.getResourceAsStream(path)) {
            if (in == null) {
              throw new AssertionError("找不到 schema：" + path);
            }
            return REGISTRY.getSchema(CliHarness.MAPPER.readTree(in));
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
  }
}
