package io.dcmknife.cli.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.dcmknife.cli.CliHarness;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import java.io.PrintStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommandToolsTest {
  private static final ObjectMapper M = new ObjectMapper();
  static final Set<String> HIDDEN =
      Set.of("format", "home", "verbose", "no_color", "help", "version", "confirm_production", "yes");

  @TempDir Path home;
  private CommandTools tools;
  private Map<String, ObjectNode> byName;

  @BeforeEach
  void setUp() {
    tools = new CommandTools(home, new PrintStream(OutputStream.nullOutputStream()));
    byName = tools.list().stream().collect(Collectors.toMap(t -> t.path("name").asText(), t -> t));
  }

  static CallContext ctx() {
    return new CallContext(new StopSignal(), CallContext.Progress.NONE, CallContext.Elicitation.UNSUPPORTED);
  }

  private static void leaves(JsonNode cmd, String prefix, List<String> out) {
    String name = prefix.isEmpty() ? cmd.path("name").asText() : prefix + "_" + cmd.path("name").asText();
    if (cmd.path("subcommands").isEmpty()) {
      out.add(name);
    }
    cmd.path("subcommands").forEach(s -> leaves(s, name, out));
  }

  @Test
  void everyLeafCommandBecomesATool() {
    var caps = CliHarness.run("capabilities", "--format", "json").stdoutJson();
    List<String> expected = new ArrayList<>();
    caps.at("/result/commands").forEach(c -> leaves(c, "", expected));
    expected.removeAll(List.of("ui", "mcp", "scp_store", "scp_mwl", "scp_qr", "scp_hl7"));
    for (String type : List.of("store", "mwl", "qr", "hl7")) {
      for (String action : List.of("start", "status", "stop")) {
        expected.add("scp_" + type + "_" + action);
      }
    }
    assertThat(byName.keySet()).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(byName.keySet()).contains("echo", "find", "node_add", "charset_check", "dump", "store");
    assertThat(byName.get("echo").path("description").asText()).contains("C-ECHO");
  }

  @Test
  void propertyNamesAreAsciiIdentifiers() {
    byName.values().forEach(t -> t.at("/inputSchema/properties").fieldNames()
        .forEachRemaining(n -> assertThat(n).as(t.path("name").asText()).matches("[a-z][a-z0-9_]{0,63}")));
  }

  @Test
  void hiddenOptionsAreNotExposed() {
    byName.values().forEach(t -> {
      Set<String> props = new HashSet<>();
      t.at("/inputSchema/properties").fieldNames().forEachRemaining(props::add);
      assertThat(props).as(t.path("name").asText()).doesNotContainAnyElementsOf(HIDDEN);
    });
    assertThat(byName.get("store").at("/inputSchema/properties").has("parallel")).isTrue();
  }

  @Test
  void optionTypesFollowMetadata() {
    JsonNode edit = byName.get("edit").at("/inputSchema/properties");
    assertThat(edit.at("/set/type").asText()).isEqualTo("array");
    assertThat(edit.at("/set/items/type").asText()).isEqualTo("string");
    assertThat(edit.at("/in_place/type").asText()).isEqualTo("boolean");
    assertThat(edit.at("/output/type").asText()).isEqualTo("string");
    JsonNode level = byName.get("find").at("/inputSchema/properties/level");
    assertThat(level.path("enum").isArray()).isTrue();
    assertThat(level.path("enum").toString()).contains("STUDY", "MWL");
  }

  @Test
  void requiredPositionalIsRequired() {
    JsonNode dump = byName.get("dump").path("inputSchema");
    assertThat(dump.at("/properties/paths/type").asText()).isEqualTo("array");
    assertThat(dump.path("required").toString()).contains("\"paths\"");
    JsonNode echo = byName.get("echo").path("inputSchema");
    assertThat(echo.at("/properties/node/type").asText()).isEqualTo("string");
    assertThat(echo.path("required").toString()).contains("\"node\"");
    JsonNode find = byName.get("find").path("inputSchema");
    assertThat(find.path("required").toString()).contains("\"node\"", "\"level\"");
  }

  @Test
  void outputSchemaWrapsResultSchema() throws Exception {
    JsonNode schema = byName.get("dump").path("outputSchema");
    assertThat(schema.path("type").asText()).isEqualTo("object");
    assertThat(schema.at("/properties/result").isEmpty()).isFalse();
    TestDicom.ct().patient("张^三", "P1").write(home.resolve("data/a.dcm"));
    ToolResult r = tools.call("dump", M.readTree("{\"paths\":[\"" + json(home.resolve("data/a.dcm")) + "\"]}"),
        ctx());
    assertThat(r.isError()).as(r.structured().toString()).isFalse();
    var validator = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(schema);
    assertThat(validator.validate(r.structured())).isEmpty();
    for (ObjectNode t : byName.values()) {
      SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(t.path("outputSchema"));
    }
  }

  @Test
  void echoCallReturnsEnvelope() throws Exception {
    try (var scp = TestScp.start("ECHOSCP").withEcho()) {
      ToolResult r = tools.call("echo", M.readTree("{\"node\":\"ECHOSCP@127.0.0.1:" + scp.port() + "\"}"), ctx());
      assertThat(r.isError()).as(r.structured().toString()).isFalse();
      assertThat(r.structured().path("schema").asText()).isEqualTo("dcmknife/v1");
      assertThat(r.structured().path("command").asText()).isEqualTo("echo");
      assertThat(r.structured().path("ok").asBoolean()).isTrue();
    }
  }

  @Test
  void failedCommandSetsIsError() throws Exception {
    ToolResult r = tools.call("echo", M.readTree("{\"node\":\"X@127.0.0.1:" + TestScp.freePort()
        + "\",\"connect_timeout\":\"2\"}"), ctx());
    assertThat(r.isError()).isTrue();
    assertThat(r.structured().path("ok").asBoolean()).isFalse();
    assertThat(r.structured().at("/error/code").asText()).isNotEmpty();
  }

  @Test
  void unknownArgumentIsInvalidArgument() throws Exception {
    ToolResult r = tools.call("echo", M.readTree("{\"node\":\"X@127.0.0.1:104\",\"bogus\":1}"), ctx());
    assertThat(r.isError()).isTrue();
    assertThat(r.structured().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
    assertThat(r.structured().at("/error/message").asText()).contains("bogus");
  }

  @Test
  void valuesLookingLikeOptionsAreNeverParsedAsOptions() throws Exception {
    // picocli 拒绝与选项同名的值；无论接受还是拒绝，都不能变成 --production 开关
    tools.call("node_add", M.readTree("{\"name\":\"n1\",\"address\":\"A@h:104\","
        + "\"description\":\"--production\"}"), ctx());
    tools.call("node_add", M.readTree("{\"name\":\"--production\",\"address\":\"A@h:104\"}"), ctx());
    ToolResult list = tools.call("node_list", M.createObjectNode(), ctx());
    assertThat(list.structured().at("/result/nodes").toString()).doesNotContain("\"production\":true");
  }

  @Test
  void unknownToolIsMcpError() {
    assertThatExceptionOfType(McpError.class).isThrownBy(() -> tools.call("ui", M.createObjectNode(), ctx()))
        .extracting(McpError::code).isEqualTo(McpError.INVALID_PARAMS);
  }

  static String json(Path p) {
    return p.toString().replace("\\", "\\\\");
  }

  @Test
  void lineBufferWithCallbackKeepsOnlyTheLastLine() {
    List<String> seen = new ArrayList<>();
    var buffer = new CommandTools.LineBuffer(seen::add);
    byte[] chunk = ("{\"event\":\"file_stored\",\"n\":\"" + "x".repeat(100) + "\"}\n")
        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    for (int i = 0; i < 10_000; i++) {
      buffer.write(chunk, 0, chunk.length);
    }
    byte[] last = "\n{\"ok\":true}\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    buffer.write(last, 0, last.length);
    assertThat(seen).hasSize(10_001);
    assertThat(buffer.text().strip()).isEqualTo("{\"ok\":true}");
  }

  @Test
  void lineBufferWithoutCallbackKeepsEverything() {
    var buffer = new CommandTools.LineBuffer(null);
    byte[] bytes = "a\nb\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    buffer.write(bytes, 0, bytes.length);
    assertThat(buffer.text()).isEqualTo("a\nb\n");
  }

  @Test
  void onlyScpStatusAndStopRunOutsideTheSerialExecutor() {
    for (String type : List.of("store", "mwl", "qr", "hl7")) {
      assertThat(tools.concurrent("scp_" + type + "_status")).isTrue();
      assertThat(tools.concurrent("scp_" + type + "_stop")).isTrue();
      assertThat(tools.concurrent("scp_" + type + "_start")).isFalse();
    }
    assertThat(tools.concurrent("dump")).isFalse();
    assertThat(tools.concurrent("nope")).isFalse();
  }
}
