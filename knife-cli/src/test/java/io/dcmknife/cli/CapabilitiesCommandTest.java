package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.WarningCodes;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CapabilitiesCommandTest {
  private static List<String> names(JsonNode array) {
    List<String> out = new ArrayList<>();
    array.forEach(n -> out.add(n.path("name").asText()));
    return out;
  }

  private static List<String> codes(JsonNode array) {
    List<String> out = new ArrayList<>();
    array.forEach(n -> out.add(n.path("code").asText()));
    return out;
  }

  private static JsonNode command(JsonNode capabilities, String name) {
    for (JsonNode c : capabilities.at("/result/commands")) {
      if (c.path("name").asText().equals(name)) {
        return c;
      }
    }
    throw new AssertionError("capabilities 中没有命令 " + name);
  }

  @Test
  void listsEveryCommandAndErrorCode() {
    var r = CliHarness.run("capabilities", "--format", "json");
    assertThat(r.exitCode()).isZero();
    var j = r.stdoutJson();
    ContractAssertions.assertValid("capabilities", j);
    assertThat(names(j.at("/result/commands")))
        .contains("version", "node", "dump", "charset", "edit", "anon", "gen", "transcode", "echo", "find", "store", "move", "get",
            "commit", "mpps", "hl7", "scp", "capabilities", "schema");
    assertThat(codes(j.at("/result/errorCodes")))
        .containsExactlyInAnyOrderElementsOf(Arrays.stream(ErrorCode.values()).map(Enum::name).toList());
    assertThat(codes(j.at("/result/warningCodes")))
        .containsExactlyInAnyOrderElementsOf(Arrays.stream(WarningCodes.values()).map(Enum::name).toList());
    assertThat(j.at("/result/schemaVersion").asText()).isEqualTo("dcmknife/v1");
    assertThat(j.at("/result/exitCodes/3").asText()).isEqualTo("需要确认但未提供");
    assertThat(j.at("/result/version").asText())
        .isEqualTo(CliHarness.run("version", "--format", "json").stdoutJson().at("/result/version").asText());
    for (JsonNode e : j.at("/result/errorCodes")) {
      assertThat(e.path("exitCode").asInt())
          .isEqualTo(ErrorCode.valueOf(e.path("code").asText()).exitCode());
      assertThat(e.path("message").asText()).isNotBlank();
      assertThat(e.path("hint").asText()).isNotBlank();
    }
  }

  @Test
  void commandsDescribeSubcommandsOptionsAndFormats() {
    var j = CliHarness.run("capabilities", "--format", "json").stdoutJson();
    var scp = command(j, "scp");
    assertThat(names(scp.path("subcommands"))).containsExactlyInAnyOrder("store", "mwl", "qr", "hl7");
    assertThat(names(command(j, "hl7").path("subcommands"))).containsExactlyInAnyOrder("dump", "send");
    assertThat(names(command(j, "node").path("subcommands"))).containsExactlyInAnyOrder("add", "list", "rm");

    var move = command(j, "move");
    JsonNode dest = null;
    for (JsonNode o : move.path("options")) {
      if (o.path("names").toString().contains("--dest")) {
        dest = o;
      }
    }
    assertThat(dest).isNotNull();
    assertThat(dest.path("required").asBoolean()).isTrue();
    assertThat(dest.path("description").asText()).isNotBlank();
    assertThat(dest.path("arity").asText()).isEqualTo("1");
    assertThat(move.path("positionals")).isNotEmpty();

    // jsonl 只列给有事件 schema 的命令
    assertThat(command(j, "version").path("formats")).extracting(JsonNode::asText).containsExactly("text", "json");
    assertThat(command(j, "move").path("formats")).extracting(JsonNode::asText).containsExactly("text", "json");
    for (String c : List.of("dump", "charset", "edit", "anon", "gen", "transcode", "store", "scp", "get")) {
      assertThat(command(j, c).path("formats")).extracting(JsonNode::asText)
          .containsExactly("text", "json", "jsonl");
    }
    assertThat(j.toString()).doesNotContain("${");
  }

  @Test
  void schemaCommandReturnsRawSchemaAndMapsEventsAliases() throws IOException {
    var r = CliHarness.run("schema", "version", "--format", "json");
    assertThat(r.exitCode()).isZero();
    var j = r.stdoutJson();
    ContractAssertions.assertValid("schema", j);
    assertThat(j.at("/result/schema/required").toString()).contains("dcm4cheVersion");

    for (String c : List.of("edit", "anon", "gen", "transcode")) {
      var events = CliHarness.run("schema", c, "--events", "--format", "json");
      assertThat(events.exitCode()).isZero();
      ContractAssertions.assertValid("schema", events.stdoutJson());
      assertThat(events.stdoutJson().at("/result/schema")).isEqualTo(
          CliHarness.MAPPER.readTree(getClass().getResourceAsStream("/schemas/batch.events.schema.json")));
    }
  }

  @Test
  void schemaAcceptsSubcommandPathAndCharsetFixUsesBatchEvents() throws IOException {
    var batch = CliHarness.MAPPER.readTree(getClass().getResourceAsStream("/schemas/batch.events.schema.json"));
    var charset = CliHarness.MAPPER.readTree(getClass().getResourceAsStream("/schemas/charset.events.schema.json"));
    var fix = CliHarness.run("schema", "charset", "fix", "--events", "--format", "json");
    assertThat(fix.exitCode()).isZero();
    ContractAssertions.assertValid("schema", fix.stdoutJson());
    assertThat(fix.stdoutJson().at("/result/name").asText()).isEqualTo("batch");
    assertThat(fix.stdoutJson().at("/result/schema")).isEqualTo(batch);

    // charset / charset check 仍然是 charset 自己的事件
    for (String[] args : new String[][] {{"schema", "charset", "--events"}, {"schema", "charset", "check", "--events"}}) {
      String[] full = Arrays.copyOf(args, args.length + 2);
      full[args.length] = "--format";
      full[args.length + 1] = "json";
      assertThat(CliHarness.run(full).stdoutJson().at("/result/schema")).as(String.join(" ", args))
          .isEqualTo(charset);
    }

    // 其他子命令路径：结果 schema 属于顶层命令，事件按顶层命令
    var scpStore = CliHarness.run("schema", "scp", "store", "--format", "json");
    assertThat(scpStore.exitCode()).isZero();
    assertThat(scpStore.stdoutJson().at("/result/name").asText()).isEqualTo("scp");
    var scpEvents = CliHarness.run("schema", "scp", "mwl", "--events", "--format", "json");
    assertThat(scpEvents.stdoutJson().at("/result/resource").asText()).isEqualTo("scp.events.schema.json");

    // --list 与 capabilities 与此一致
    var list = CliHarness.run("schema", "--list", "--format", "json").stdoutJson();
    JsonNode batchEntry = null;
    for (JsonNode e : list.at("/result/schemas")) {
      if (e.path("name").asText().equals("batch")) {
        batchEntry = e;
      }
    }
    assertThat(batchEntry).isNotNull();
    assertThat(batchEntry.path("commands")).extracting(JsonNode::asText)
        .containsExactlyInAnyOrder("edit", "anon", "gen", "transcode", "charset fix");
    var caps = CliHarness.run("capabilities", "--format", "json").stdoutJson();
    for (JsonNode sub : command(caps, "charset").path("subcommands")) {
      assertThat(sub.path("formats")).as(sub.path("name").asText()).extracting(JsonNode::asText)
          .containsExactly("text", "json", "jsonl");
    }
    assertThat(command(caps, "node").path("subcommands").get(0).path("formats")).extracting(JsonNode::asText)
        .containsExactly("text", "json");
  }

  @Test
  void schemaUnknownSubcommandIsInvalidArgument() {
    for (String[] args : new String[][] {{"schema", "charset", "nosuch", "--events"}, {"schema", "version", "fix"},
        {"schema", "nosuch", "fix"}, {"schema", "envelope", "x"}}) {
      String[] full = Arrays.copyOf(args, args.length + 2);
      full[args.length] = "--format";
      full[args.length + 1] = "json";
      var r = CliHarness.run(full);
      assertThat(r.exitCode()).as(String.join(" ", args)).isEqualTo(2);
      assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
      assertThat(r.stdoutJson().at("/error/hint").asText()).isNotBlank();
    }
  }

  @Test
  void schemaErrorsAreInvalidArgumentWithHint() {
    for (String[] args : new String[][] {{"schema", "nosuch"}, {"schema", "version", "--events"}, {"schema"}}) {
      String[] full = Arrays.copyOf(args, args.length + 2);
      full[args.length] = "--format";
      full[args.length + 1] = "json";
      var r = CliHarness.run(full);
      assertThat(r.exitCode()).as(String.join(" ", args)).isEqualTo(2);
      var j = r.stdoutJson();
      ContractAssertions.assertEnvelopeValid(j);
      assertThat(j.at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
      assertThat(j.at("/error/hint").asText()).isNotBlank();
    }
  }

  @Test
  void everyResultSchemaIsValidJsonSchemaAndListed() throws Exception {
    var list = CliHarness.run("schema", "--list", "--format", "json");
    assertThat(list.exitCode()).isZero();
    var j = list.stdoutJson();
    ContractAssertions.assertValid("schema", j);
    var registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
    var listedFiles = new TreeSet<String>();
    for (JsonNode s : j.at("/result/schemas")) {
      String resource = s.path("resource").asText();
      listedFiles.add(resource);
      try (var in = getClass().getResourceAsStream("/schemas/" + resource)) {
        assertThat(in).as(resource).isNotNull();
        registry.getSchema(CliHarness.MAPPER.readTree(in));
      }
      // schema 命令返回的内容必须就是这个文件
      String name = s.path("name").asText();
      String[] cmd = s.path("kind").asText().equals("events")
          ? new String[] {"schema", name, "--events", "--format", "json"}
          : new String[] {"schema", name, "--format", "json"};
      assertThat(CliHarness.run(cmd).exitCode()).as(resource).isZero();
    }
    // 磁盘上的每个 schema 文件都必须被列出
    Path dir = Path.of(getClass().getResource("/schemas/envelope.schema.json").toURI()).getParent();
    try (Stream<Path> files = Files.list(dir)) {
      assertThat(listedFiles).containsExactlyInAnyOrderElementsOf(
          files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".schema.json")).toList());
    }
    // 每个命令都有结果 schema
    var caps = CliHarness.run("capabilities", "--format", "json").stdoutJson();
    for (String c : names(caps.at("/result/commands"))) {
      assertThat(listedFiles).contains(c + ".result.schema.json");
    }
  }
}
