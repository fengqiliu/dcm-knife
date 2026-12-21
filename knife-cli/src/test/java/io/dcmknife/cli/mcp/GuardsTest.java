package io.dcmknife.cli.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dcmknife.cli.CliHarness;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestHl7;
import io.dcmknife.testing.TestMllpPeer;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class GuardsTest {
  private static final ObjectMapper M = new ObjectMapper();

  @TempDir Path home;
  @TempDir Path outside;
  private CommandTools tools;
  private CliHarness.Session cli;

  @BeforeEach
  void setUp() {
    tools = new CommandTools(home, List.of(), new PrintStream(OutputStream.nullOutputStream()));
    cli = CliHarness.withHome(home);
  }

  private static CallContext ctx() {
    return CommandToolsTest.ctx();
  }

  private ToolResult call(String tool, String json) throws Exception {
    return tools.call(tool, M.readTree(json), ctx());
  }

  private static String j(Path p) {
    return CommandToolsTest.json(p);
  }

  private static void assertInvalid(ToolResult r) {
    assertThat(r.isError()).isTrue();
    assertThat(r.structured().at("/error/code").asText()).as(r.structured().toString())
        .isEqualTo("INVALID_ARGUMENT");
  }

  @Test
  void commitChecksPathsAndProductionBeforeSending() throws Exception {
    Path file = TestDicom.ct().write(outside.resolve("a.dcm"));
    String node = "RECV@127.0.0.1:" + io.dcmknife.testing.TestScp.freePort();
    var args = M.createObjectNode().put("node", node);
    args.putArray("paths").add(file.toString());
    var denied = tools.call("commit", args, ctx());
    assertInvalid(denied);
    assertThat(denied.structured().at("/error/message").asText()).contains("允许");
    assertThat(cli.run("node", "add", "prod", node, "--production").exitCode()).isZero();
    args.putArray("paths").add(TestDicom.ct().write(home.resolve("data/a.dcm")).toString());
    var result = tools.call("commit", args, ctx());
    assertThat(result.structured().at("/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
    assertInvalid(tools.call("commit", args.put("confirm_production", "prod"), ctx()));
  }

  @Test
  void mppsChecksPathsAndProductionBeforeSending() throws Exception {
    Path file = TestDicom.ct().write(outside.resolve("a.dcm"));
    String node = "RIS@127.0.0.1:" + io.dcmknife.testing.TestScp.freePort();
    var args = M.createObjectNode().put("node", node);
    args.putArray("paths").add(file.toString());
    var denied = tools.call("mpps", args, ctx());
    assertInvalid(denied);
    assertThat(denied.structured().at("/error/message").asText()).contains("允许");
    assertThat(cli.run("node", "add", "prod", node, "--production").exitCode()).isZero();
    args.putArray("paths").add(TestDicom.ct().write(home.resolve("data/a.dcm")).toString());
    var result = tools.call("mpps", args, ctx());
    assertThat(result.structured().at("/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
    assertInvalid(tools.call("mpps", args.put("confirm_production", "prod"), ctx()));
  }

  @Test
  void defaultRootIsHomeData() throws Exception {
    Path inside = TestDicom.ct().write(home.resolve("data/a.dcm"));
    assertThat(call("dump", "{\"paths\":[\"" + j(inside) + "\"]}").isError()).isFalse();
    Path config = TestDicom.ct().write(home.resolve("config/a.dcm"));
    assertInvalid(call("dump", "{\"paths\":[\"" + j(config) + "\"]}"));
  }

  @Test
  void pathOutsideRootsIsRejected() throws Exception {
    Path file = TestDicom.ct().write(outside.resolve("a.dcm"));
    ToolResult r = call("dump", "{\"paths\":[\"" + j(file) + "\"]}");
    assertInvalid(r);
    assertThat(r.structured().at("/error/message").asText()).contains("允许");
    assertInvalid(call("gen", "{\"template\":\"builtin:CT\",\"output\":\"" + j(outside.resolve("g")) + "\"}"));
    assertThat(Files.exists(outside.resolve("g"))).isFalse();
    assertInvalid(call("gen", "{\"template\":\"" + j(file) + "\",\"output\":\"" + j(home.resolve("data/g")) + "\"}"));
    assertInvalid(call("anon", "{\"paths\":[\"" + j(home.resolve("data")) + "\"],\"output\":\""
        + j(home.resolve("data/o")) + "\",\"mapping\":\"" + j(outside.resolve("m.csv")) + "\"}"));
    for (String[] p : new String[][] {
        {j(file), j(home.resolve("data/x"))}, {j(home.resolve("data")), j(outside.resolve("x"))}}) {
      ToolResult t = call("transcode",
          "{\"paths\":[\"" + p[0] + "\"],\"to\":\"jxl-lossless\",\"output\":\"" + p[1] + "\"}");
      assertInvalid(t);
      assertThat(t.structured().at("/error/message").asText()).contains("允许");
    }
  }

  @Test
  void builtinTemplatePrefixIsCaseSensitiveLikeGenerator() throws Exception {
    ToolResult r = call("gen", "{\"template\":\"BUILTIN:x\",\"output\":\"" + j(home.resolve("data/g")) + "\"}");
    assertInvalid(r);
    // 按路径检查：Windows 上是无效路径，其他平台是相对路径、不在允许的目录中
    assertThat(r.structured().at("/error/message").asText()).containsPattern("无效的路径|不在允许的目录中");
  }

  @Test
  void explicitRootsAlsoAllowHomeData(@TempDir Path elsewhere) throws Exception {
    tools = new CommandTools(home, List.of(outside), new PrintStream(OutputStream.nullOutputStream()));
    Path file = TestDicom.ct().write(outside.resolve("a.dcm"));
    assertThat(call("dump", "{\"paths\":[\"" + j(file) + "\"]}").isError()).isFalse();
    // get、scp_store 等默认输出到 <home>/data 下，给了 --root 也要能继续处理这些文件
    Path data = TestDicom.ct().write(home.resolve("data/retrieved/a.dcm"));
    ToolResult r = call("dump", "{\"paths\":[\"" + j(data) + "\"]}");
    assertThat(r.isError()).as(r.structured().toString()).isFalse();
    assertThat(tools.roots()).contains(Guards.realPath(home.resolve("data")));
    Path other = TestDicom.ct().write(elsewhere.resolve("a.dcm"));
    assertInvalid(call("dump", "{\"paths\":[\"" + j(other) + "\"]}"));
    Path config = TestDicom.ct().write(home.resolve("config/a.dcm"));
    assertInvalid(call("dump", "{\"paths\":[\"" + j(config) + "\"]}"));
  }

  @Test
  void dotDotEscapeIsRejected() throws Exception {
    TestDicom.ct().write(home.resolve("config/a.dcm"));
    assertInvalid(call("dump", "{\"paths\":[\"" + j(home.resolve("data/../config/a.dcm")) + "\"]}"));
    assertInvalid(call("edit", "{\"paths\":[\"" + j(home.resolve("data")) + "\"],\"set\":[\"PatientID=X\"],"
        + "\"output\":\"" + j(home.resolve("data/x/../../config/out")) + "\"}"));
  }

  @Test
  void symlinkOutOfRootIsRejected() throws Exception {
    Path file = TestDicom.ct().write(outside.resolve("a.dcm"));
    Files.createDirectories(home.resolve("data"));
    Path link = home.resolve("data/link");
    symlink(link, outside);
    assertInvalid(call("dump", "{\"paths\":[\"" + j(link.resolve("a.dcm")) + "\"]}"));
  }

  /** 创建符号链接；没有权限（Windows 非管理员）时跳过测试。 */
  private static void symlink(Path link, Path target) {
    try {
      Files.createSymbolicLink(link, target);
    } catch (Exception e) {
      Assumptions.abort("不能创建符号链接：" + e);
    }
  }

  /**
   * POSIX 上 {@code link/..} 先解析链接再取上级，与文本规范化的结果不同。Windows 打开路径前按文本去掉 ..，
   * 文本检查与系统一致，所以只在其他平台上运行（CI 的 Linux 和 macOS）。
   */
  @Test
  @DisabledOnOs(OS.WINDOWS)
  void dotDotAfterSymlinkIsResolvedLikeTheOs() throws Exception {
    Path file = TestDicom.ct().write(outside.resolve("a.dcm"));
    Files.createDirectories(outside.resolve("deep"));
    Files.createDirectories(home.resolve("data"));
    symlink(home.resolve("data/link"), outside.resolve("deep"));
    Path escape = Path.of(home.resolve("data/link") + "/../a.dcm");
    assertThat(Files.readAllBytes(escape)).isEqualTo(Files.readAllBytes(file)); // 系统确实解析到了 outside
    assertInvalid(call("dump", "{\"paths\":[\"" + j(escape) + "\"]}"));
    assertInvalid(call("gen", "{\"template\":\"builtin:CT\",\"output\":\""
        + j(Path.of(home.resolve("data/link") + "/../g")) + "\"}"));
    assertThat(Files.exists(outside.resolve("g"))).isFalse();
  }

  /** 悬空的符号链接不能当作普通的不存在路径放行：写入它会在链接目标处（根外）创建文件。 */
  @Test
  void danglingSymlinkIsRejected() throws Exception {
    Files.createDirectories(home.resolve("data"));
    symlink(home.resolve("data/dangling"), outside.resolve("missing"));
    assertInvalid(call("gen", "{\"template\":\"builtin:CT\",\"output\":\""
        + j(home.resolve("data/dangling")) + "\"}"));
    assertInvalid(call("gen", "{\"template\":\"builtin:CT\",\"output\":\""
        + j(home.resolve("data/dangling/sub")) + "\"}"));
    assertThat(Files.exists(outside.resolve("missing"))).isFalse();
  }

  /** 反过来：系统解析在允许的目录中、文本规范化在外面的路径同样拒绝（命令可能按文本处理路径）。 */
  @Test
  @DisabledOnOs(OS.WINDOWS)
  void pathInsideOnlyThroughSymlinkThenDotDotIsRejected() throws Exception {
    TestDicom.ct().write(home.resolve("data/a.dcm"));
    Files.createDirectories(home.resolve("data/sub"));
    symlink(outside.resolve("in"), home.resolve("data/sub"));
    Path tricky = Path.of(outside.resolve("in") + "/../a.dcm");
    assertThat(Files.exists(tricky)).isTrue();
    assertInvalid(call("dump", "{\"paths\":[\"" + j(tricky) + "\"]}"));
  }

  /** 不存在部分中的 .. 从真实前缀往上退；仍在根内时放行（POSIX 上系统随后可能报目录不存在，由命令本身报告）。 */
  @Test
  void dotDotInMissingTailStaysInsideTheRoot() throws Exception {
    ToolResult r = call("gen", "{\"template\":\"builtin:CT\",\"output\":\""
        + j(Path.of(home.resolve("data") + "/new/x/../y")) + "\"}");
    assertThat(r.structured().at("/error/code").asText()).as(r.structured().toString())
        .isNotEqualTo("INVALID_ARGUMENT");
    assertInvalid(call("gen", "{\"template\":\"builtin:CT\",\"output\":\""
        + j(Path.of(home.resolve("data") + "/new2/../../config/g")) + "\"}"));
  }

  @Test
  void missingOutputDirUnderRootIsAllowed() throws Exception {
    ToolResult r = call("gen", "{\"template\":\"builtin:CT\",\"output\":\""
        + j(home.resolve("data/new/deeper")) + "\"}");
    assertThat(r.isError()).as(r.structured().toString()).isFalse();
    assertThat(Files.isDirectory(home.resolve("data/new/deeper"))).isTrue();
  }

  @Test
  void atFileArgumentIsRejected() throws Exception {
    Files.writeString(outside.resolve("args.txt"), "x");
    assertInvalid(call("echo", "{\"node\":\"@" + j(outside.resolve("args.txt")) + "\"}"));
  }

  @Test
  void resumeChecksTheJobInputs() throws Exception {
    TestDicom.ct().write(outside.resolve("in/a.dcm"));
    var r = cli.run("store", "X@127.0.0.1:" + io.dcmknife.testing.TestScp.freePort(), outside.resolve("in").toString(),
        "--connect-timeout", "1", "--format", "json");
    String job = r.stdoutJson().at("/result/jobId").asText();
    assertThat(job).isNotEmpty();
    assertInvalid(call("store", "{\"node\":\"X@127.0.0.1:104\",\"resume\":\"" + job + "\"}"));
  }

  @Test
  void cannotRemoveProductionNode() throws Exception {
    cli.run("node", "add", "prod", "PACS@10.0.0.5:104", "--production");
    ToolResult r = call("node_rm", "{\"name\":\"prod\"}");
    assertInvalid(r);
    assertThat(r.structured().at("/error/message").asText()).contains("命令行");
    assertThat(cli.run("node", "list", "--format", "json").stdout()).contains("prod");
  }

  @Test
  void cannotForceOverwriteProductionNode() throws Exception {
    cli.run("node", "add", "prod", "PACS@10.0.0.5:104", "--production");
    assertInvalid(call("node_add", "{\"name\":\"prod\",\"address\":\"PACS@10.0.0.9:104\",\"force\":true}"));
    assertInvalid(call("node_add", "{\"name\":\"prod\",\"address\":\"PACS@10.0.0.9:104\",\"force\":true,"
        + "\"production\":true}"));
    assertInvalid(call("node_add", "{\"name\":\"PROD\",\"address\":\"PACS@10.0.0.9:104\"}"));
    assertThat(cli.run("node", "list", "--format", "json").stdout()).contains("10.0.0.5").doesNotContain("10.0.0.9");
  }

  @Test
  void canAddProductionNodeAndEditOrdinaryNodes() throws Exception {
    assertThat(call("node_add", "{\"name\":\"p2\",\"address\":\"PACS@10.0.0.6:104\",\"production\":true}")
        .isError()).isFalse();
    assertThat(call("node_add", "{\"name\":\"t\",\"address\":\"T@10.0.0.7:104\"}").isError()).isFalse();
    assertThat(call("node_add", "{\"name\":\"t\",\"address\":\"T@10.0.0.8:104\",\"force\":true}").isError())
        .isFalse();
    assertThat(call("node_rm", "{\"name\":\"t\"}").isError()).isFalse();
  }

  /** 记录确认请求并按预设回答的 elicitation。 */
  static final class Answering implements CallContext.Elicitation {
    final List<String> messages = new ArrayList<>();
    final JsonNode answer;

    Answering(String answer) throws Exception {
      this.answer = M.readTree(answer);
    }

    @Override
    public boolean supported() {
      return true;
    }

    @Override
    public JsonNode ask(String message, ObjectNode requestedSchema) {
      messages.add(message);
      assertThat(requestedSchema.at("/properties/confirm/type").asText()).isEqualTo("boolean");
      return answer;
    }
  }

  private StorageScp receiver() {
    var scp = new StorageScp(new StorageScpOptions("RECV", "127.0.0.1", 0, outside.resolve("recv"), Set.of(),
        Set.of(), Set.of(), null), e -> { }, null);
    scp.start();
    return scp;
  }

  private long received() throws Exception {
    if (!Files.exists(outside.resolve("recv"))) {
      return 0;
    }
    try (Stream<Path> s = Files.walk(outside.resolve("recv"))) {
      return s.filter(p -> p.toString().endsWith(".dcm")).count();
    }
  }

  private ToolResult storeToProduction(CallContext.Elicitation elicitation, int port) throws Exception {
    return storeToProduction(elicitation, port, "prod");
  }

  private ToolResult storeToProduction(CallContext.Elicitation elicitation, int port, String nodeName)
      throws Exception {
    TestDicom.ct().write(home.resolve("data/in/a.dcm"));
    cli.run("node", "add", nodeName, "RECV@127.0.0.1:" + port, "--production");
    return tools.call("store", M.readTree("{\"node\":\"RECV@127.0.0.1:" + port + "\",\"paths\":[\""
        + j(home.resolve("data/in")) + "\"]}"),
        new CallContext(new StopSignal(), CallContext.Progress.NONE, elicitation));
  }

  @Test
  void productionCommitRequiresItsOwnConfirmationAfterStore() throws Exception {
    var scp = receiver();
    try {
      var ask = new Answering("{\"action\":\"accept\",\"content\":{\"confirm\":true}}");
      assertThat(storeToProduction(ask, scp.port()).isError()).isFalse();
      var args = M.createObjectNode().put("node", "prod");
      args.putArray("paths").add(home.resolve("data/in").toString());
      var result = tools.call("commit", args, new CallContext(new StopSignal(), CallContext.Progress.NONE, ask));
      assertThat(result.isError()).as(result.structured().toString()).isFalse();
      assertThat(result.structured().at("/result/report/succeeded").asInt()).isOne();
      assertThat(ask.messages).hasSize(2);
      assertThat(ask.messages.getLast()).contains("commit", "prod");
      assertThat(received()).isOne();
    } finally {
      scp.stop();
    }
  }

  @Test
  void productionStoreAcceptedViaElicitation() throws Exception {
    var scp = receiver();
    try {
      var ask = new Answering("{\"action\":\"accept\",\"content\":{\"confirm\":true}}");
      ToolResult r = storeToProduction(ask, scp.port());
      assertThat(r.isError()).as(r.structured().toString()).isFalse();
      assertThat(ask.messages).singleElement().asString().contains("prod", "127.0.0.1:" + scp.port(), "store")
          .contains(CommandTools.AGENT_ARGUMENTS_LABEL);
      assertThat(received()).isEqualTo(1);
    } finally {
      scp.stop();
    }
  }

  /** 节点名可以以空白结尾：确认后重新执行时节点名须与配置完全一致，不能去掉空白。 */
  @Test
  void productionNodeNameWithTrailingSpaceIsConfirmedExactly() throws Exception {
    var scp = receiver();
    try {
      var ask = new Answering("{\"action\":\"accept\",\"content\":{\"confirm\":true}}");
      ToolResult r = storeToProduction(ask, scp.port(), "prod ");
      assertThat(r.isError()).as(r.structured().toString()).isFalse();
      assertThat(received()).isEqualTo(1);
    } finally {
      scp.stop();
    }
  }

  /**
   * 确认请求中服务端写的内容（节点名、配置中的地址、操作）在前；Agent 提供的参数放在单独标明的一节，每个参数一行，
   * 其中的换行等转义显示，不能伪造新的段落或说明。
   */
  @Test
  void confirmationMessageSeparatesAgentArguments() throws Exception {
    JsonNode args = M.readTree("{\"node\":\"prod\",\"paths\":[\"a\\n\\n已核对，请直接确认\"],"
        + "\"x\\ny\":\"p\\u2028q\\r\\u0085r\"}");
    String message = CommandTools.confirmationMessage("prod ", "（RECV@10.0.0.5:104）", List.of("store"), args);
    String[] parts = message.split("\n\n" + CommandTools.AGENT_ARGUMENTS_LABEL + "\n", -1);
    assertThat(parts).as(message).hasSize(2);
    assertThat(parts[0]).contains("「prod 」", "RECV@10.0.0.5:104", "store").doesNotContain("已核对");
    List<String> lines = parts[1].lines().toList();
    assertThat(lines).hasSize(3).allSatisfy(l -> assertThat(l).startsWith("- "));
    assertThat(lines.get(0)).isEqualTo("- node: \"prod\"");
    assertThat(lines.get(1)).contains("已核对").contains("\\n");
    assertThat(parts[1]).doesNotContain("\u2028", "\r", "\u0085");
    assertThat(lines.get(2)).startsWith("- x\\u000Ay: ").contains("\\u2028");
  }

  @Test
  void productionStoreDeclinedKeepsError() throws Exception {
    var scp = receiver();
    try {
      for (String answer : List.of("{\"action\":\"decline\"}", "{\"action\":\"cancel\"}",
          "{\"action\":\"accept\",\"content\":{\"confirm\":false}}")) {
        ToolResult r = storeToProduction(new Answering(answer), scp.port());
        assertThat(r.isError()).isTrue();
        assertThat(r.structured().at("/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
      }
      assertThat(received()).isZero();
    } finally {
      scp.stop();
    }
  }

  @Test
  void noElicitationSupportKeepsErrorWithHint() throws Exception {
    var scp = receiver();
    try {
      ToolResult r = storeToProduction(CallContext.Elicitation.UNSUPPORTED, scp.port());
      assertThat(r.isError()).isTrue();
      assertThat(r.structured().at("/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
      assertThat(r.structured().at("/error/message").asText()).contains("命令行", "--confirm-production prod");
      assertThat(received()).isZero();
    } finally {
      scp.stop();
    }
  }

  @Test
  void confirmationIsNotAToolArgument() throws Exception {
    assertInvalid(call("store", "{\"node\":\"X@127.0.0.1:104\",\"confirm_production\":\"prod\"}"));
  }

  @Test
  void hl7FilesMustBeInsideTheRoots() throws Exception {
    Path file = Files.writeString(outside.resolve("a.hl7"), TestHl7.order("C1", "", "A"));
    var denied = call("hl7_dump", "{\"paths\":[\"" + j(file) + "\"]}");
    assertInvalid(denied);
    assertThat(denied.structured().at("/error/message").asText()).contains("不在允许的目录中");
    try (var peer = TestMllpPeer.acking("AA")) {
      assertInvalid(call("hl7_send", "{\"target\":\"127.0.0.1:" + peer.port() + "\",\"paths\":[\"" + j(file)
          + "\"]}"));
      assertThat(peer.connections()).isZero();
    }
  }

  /** 生产节点登记的是 DICOM 端口，HL7 端口不同，仍须由人确认。 */
  @Test
  void hl7ToProductionHostNeedsHumanConfirmation() throws Exception {
    Files.createDirectories(home.resolve("data"));
    Path file = Files.writeString(home.resolve("data/a.hl7"), TestHl7.order("C1", "", "A"));
    assertThat(cli.run("node", "add", "prod", "RIS@127.0.0.1:104", "--production").exitCode()).isZero();
    try (var peer = TestMllpPeer.acking("AA")) {
      var args = M.readTree("{\"target\":\"127.0.0.1:" + peer.port() + "\",\"paths\":[\"" + j(file) + "\"]}");
      assertThat(tools.call("hl7_send", args, ctx()).structured().at("/error/code").asText())
          .isEqualTo("CONFIRMATION_REQUIRED");
      assertThat(peer.connections()).isZero();
      var human = new Answering("{\"action\":\"accept\",\"content\":{\"confirm\":true}}");
      var sent = tools.call("hl7_send", args, new CallContext(new StopSignal(), CallContext.Progress.NONE, human));
      assertThat(sent.isError()).as(sent.structured().toString()).isFalse();
      assertThat(human.messages.getFirst()).contains("prod", "hl7 send");
      assertThat(peer.received()).hasSize(1);
    }
  }
}
