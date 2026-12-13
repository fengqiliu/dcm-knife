package io.dcmknife.cli.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class McpServerTest {
  private static final ObjectMapper M = new ObjectMapper();
  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  /** 假工具：slow 睡 300 毫秒；wait 等到被停止；ask 发起 elicitation；report 发送进度。 */
  static final class FakeTools implements McpTools {
    final List<long[]> slowSpans = new CopyOnWriteArrayList<>();
    final Map<String, Boolean> stoppedSeen = new ConcurrentHashMap<>();
    final AtomicBoolean closed = new AtomicBoolean();
    volatile CompletableFuture<Void> waitStarted = new CompletableFuture<>();

    @Override
    public List<ObjectNode> list() {
      ObjectNode tool = F.objectNode().put("name", "slow");
      tool.putObject("inputSchema").put("type", "object");
      return List.of(tool);
    }

    @Override
    public ToolResult call(String name, JsonNode arguments, CallContext ctx) {
      switch (name) {
        case "slow" -> {
          long start = System.nanoTime();
          sleep(300);
          slowSpans.add(new long[] {start, System.nanoTime()});
          return ok(F.objectNode().put("slow", true));
        }
        case "wait" -> {
          waitStarted.complete(null);
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
          while (!ctx.stop().stopped() && System.nanoTime() < deadline) {
            sleep(5);
          }
          stoppedSeen.put("wait", ctx.stop().stopped());
          return ok(F.objectNode());
        }
        case "ask" -> {
          if (!ctx.elicitation().supported()) {
            return ok(F.objectNode().put("supported", false));
          }
          ObjectNode schema = F.objectNode().put("type", "object");
          JsonNode answer = ctx.elicitation().ask("确认？", schema);
          return ok(F.objectNode().set("answer", answer));
        }
        case "report" -> {
          ctx.progress().report(1, 2.0, "一半");
          return ok(F.objectNode());
        }
        case "quick" -> {
          return ok(F.objectNode().put("quick", true));
        }
        default -> throw new McpError(McpError.INVALID_PARAMS, "未知工具 " + name);
      }
    }

    @Override
    public boolean concurrent(String name) {
      return "quick".equals(name);
    }

    @Override
    public void close() {
      closed.set(true);
    }

    private static ToolResult ok(ObjectNode result) {
      ObjectNode env = F.objectNode().put("ok", true);
      env.set("result", result);
      return new ToolResult(env, false, null);
    }

    private static void sleep(long ms) {
      try {
        Thread.sleep(ms);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** 把输出按行解析为 JSON 放进队列。 */
  static final class LineSink extends OutputStream {
    final BlockingQueue<JsonNode> lines = new LinkedBlockingQueue<>();
    final List<String> raw = new CopyOnWriteArrayList<>();
    private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();

    @Override
    public synchronized void write(int b) throws IOException {
      if (b == '\n') {
        String line = bytes.toString(StandardCharsets.UTF_8);
        bytes.reset();
        raw.add(line);
        lines.add(M.readTree(line));
      } else {
        bytes.write(b);
      }
    }
  }

  private final FakeTools tools = new FakeTools();
  private final LineSink sink = new LineSink();
  private PipedOutputStream client;
  private CompletableFuture<Integer> serving;

  private void start() throws IOException {
    start(McpServer.ELICITATION_TIMEOUT);
  }

  private void start(java.time.Duration elicitationTimeout) throws IOException {
    var in = new PipedInputStream(1 << 16);
    client = new PipedOutputStream(in);
    var out = new PrintStream(sink, true, StandardCharsets.UTF_8);
    var server = new McpServer(in, out, tools, new McpOptions("9.9.9", "说明"), elicitationTimeout);
    serving = CompletableFuture.supplyAsync(server::serve);
  }

  @AfterEach
  void close() throws IOException {
    if (client != null) {
      client.close();
    }
  }

  private void send(String json) throws IOException {
    client.write((json + "\n").getBytes(StandardCharsets.UTF_8));
    client.flush();
  }

  private JsonNode next() throws InterruptedException {
    JsonNode line = sink.lines.poll(10, TimeUnit.SECONDS);
    assertThat(line).as("等待服务端输出超时").isNotNull();
    return line;
  }

  private void initialize(boolean elicitation) throws Exception {
    send("{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\","
        + "\"capabilities\":" + (elicitation ? "{\"elicitation\":{}}" : "{}")
        + ",\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}");
    next();
    send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
  }

  @Test
  void initializeNegotiatesVersion() throws Exception {
    start();
    send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\","
        + "\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}");
    JsonNode r = next();
    assertThat(r.path("id").asInt()).isEqualTo(1);
    assertThat(r.at("/result/protocolVersion").asText()).isEqualTo("2025-06-18");
    assertThat(r.at("/result/capabilities/tools").isObject()).isTrue();
    assertThat(r.at("/result/serverInfo/name").asText()).isEqualTo("dcmknife");
    assertThat(r.at("/result/serverInfo/version").asText()).isEqualTo("9.9.9");
    assertThat(r.at("/result/instructions").asText()).isEqualTo("说明");

    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"1999-01-01\"}}");
    assertThat(next().at("/result/protocolVersion").asText()).isEqualTo(McpServer.SUPPORTED_VERSIONS.getFirst());
  }

  @Test
  void unknownMethodReturnsMethodNotFound() throws Exception {
    start();
    send("{\"jsonrpc\":\"2.0\",\"id\":\"a\",\"method\":\"resources/list\"}");
    JsonNode r = next();
    assertThat(r.path("id").asText()).isEqualTo("a");
    assertThat(r.at("/error/code").asInt()).isEqualTo(-32601);
  }

  @Test
  void malformedLineReturnsParseError() throws Exception {
    start();
    send("{not json");
    JsonNode r = next();
    assertThat(r.path("id").isNull()).isTrue();
    assertThat(r.at("/error/code").asInt()).isEqualTo(-32700);
  }

  @Test
  void unknownToolIsInvalidParams() throws Exception {
    start();
    initialize(false);
    send("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"nope\",\"arguments\":{}}}");
    assertThat(next().at("/error/code").asInt()).isEqualTo(-32602);
  }

  @Test
  void pingReturnsEmptyResult() throws Exception {
    start();
    send("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}");
    JsonNode r = next();
    assertThat(r.path("id").asInt()).isEqualTo(7);
    assertThat(r.path("result").isObject()).isTrue();
    assertThat(r.path("result").size()).isZero();
  }

  @Test
  void toolsListAndCallResultShape() throws Exception {
    start();
    initialize(false);
    send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
    assertThat(next().at("/result/tools/0/name").asText()).isEqualTo("slow");
    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\",\"arguments\":{}}}");
    JsonNode r = next();
    assertThat(r.at("/result/structuredContent/result/slow").asBoolean()).isTrue();
    assertThat(r.at("/result/isError").asBoolean()).isFalse();
    assertThat(r.at("/result/content/0/type").asText()).isEqualTo("text");
    assertThat(M.readTree(r.at("/result/content/0/text").asText()))
        .isEqualTo(r.at("/result/structuredContent"));
  }

  @Test
  void callsAreSerialized() throws Exception {
    start();
    initialize(false);
    send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\"}}");
    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\"}}");
    assertThat(List.of(next().path("id").asInt(), next().path("id").asInt())).containsExactly(1, 2);
    assertThat(tools.slowSpans).hasSize(2);
    assertThat(tools.slowSpans.get(1)[0]).isGreaterThanOrEqualTo(tools.slowSpans.get(0)[1]);
  }

  @Test
  void cancelStopsRunningCallAndNextRequestIsServed() throws Exception {
    start();
    initialize(false);
    send("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"wait\"}}");
    tools.waitStarted.get(10, TimeUnit.SECONDS);
    send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":5,\"reason\":\"x\"}}");
    send("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\"}}");
    JsonNode r = next();
    assertThat(r.path("id").asInt()).as("被取消的请求不回响应").isEqualTo(6);
    assertThat(tools.stoppedSeen).containsEntry("wait", true);
  }

  @Test
  void concurrentToolsDoNotQueueBehindARunningCall() throws Exception {
    start();
    initialize(false);
    send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"wait\"}}");
    tools.waitStarted.get(10, TimeUnit.SECONDS);
    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"quick\"}}");
    JsonNode r = sink.lines.poll(2, TimeUnit.SECONDS);
    assertThat(r).as("quick 不应排在 wait 之后").isNotNull();
    assertThat(r.path("id").asInt()).isEqualTo(2);
    assertThat(r.at("/result/structuredContent/result/quick").asBoolean()).isTrue();
    assertThat(tools.stoppedSeen).doesNotContainKey("wait");
    send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}");
  }

  @Test
  void cancelOfQueuedCallRemovesIt() throws Exception {
    start();
    initialize(false);
    send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\"}}");
    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\"}}");
    send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":2}}");
    send("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\"}}");
    assertThat(List.of(next().path("id").asInt(), next().path("id").asInt())).containsExactly(1, 3);
    assertThat(tools.slowSpans).hasSize(2);
  }

  @Test
  void elicitationRoundTrip() throws Exception {
    start();
    initialize(true);
    send("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"ask\"}}");
    JsonNode request = next();
    assertThat(request.path("method").asText()).isEqualTo("elicitation/create");
    assertThat(request.at("/params/message").asText()).isEqualTo("确认？");
    send("{\"jsonrpc\":\"2.0\",\"id\":" + request.path("id") + ",\"result\":{\"action\":\"accept\","
        + "\"content\":{\"confirm\":true}}}");
    JsonNode r = next();
    assertThat(r.path("id").asInt()).isEqualTo(9);
    assertThat(r.at("/result/structuredContent/result/answer/action").asText()).isEqualTo("accept");
  }

  @Test
  void unansweredElicitationTimesOutAsCancel() throws Exception {
    assertThat(McpServer.ELICITATION_TIMEOUT).isEqualTo(java.time.Duration.ofMinutes(10));
    start(java.time.Duration.ofMillis(300));
    initialize(true);
    send("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"ask\"}}");
    assertThat(next().path("method").asText()).isEqualTo("elicitation/create");
    JsonNode r = next();
    assertThat(r.path("id").asInt()).isEqualTo(9);
    assertThat(r.at("/result/structuredContent/result/answer/action").asText()).isEqualTo("cancel");
  }

  @Test
  void elicitationUnsupportedWithoutClientCapability() throws Exception {
    start();
    initialize(false);
    send("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"ask\"}}");
    assertThat(next().at("/result/structuredContent/result/supported").asBoolean(true)).isFalse();
  }

  @Test
  void progressTokenProducesNotification() throws Exception {
    start();
    initialize(false);
    send("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"report\","
        + "\"_meta\":{\"progressToken\":\"tok\"}}}");
    JsonNode n = next();
    assertThat(n.path("method").asText()).isEqualTo("notifications/progress");
    assertThat(n.at("/params/progressToken").asText()).isEqualTo("tok");
    assertThat(n.at("/params/progress").asDouble()).isEqualTo(1);
    assertThat(n.at("/params/total").asDouble()).isEqualTo(2);
    assertThat(next().path("id").asInt()).isEqualTo(4);
  }

  @Test
  void eofReturnsZeroAndClosesTools() throws Exception {
    start();
    client.close();
    assertThat(serving.get(10, TimeUnit.SECONDS)).isZero();
    assertThat(tools.closed).isTrue();
  }

  @Test
  void everyOutputLineIsJsonRpc() throws Exception {
    start();
    initialize(true);
    send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}");
    next();
    assertThat(sink.raw).allSatisfy(line -> {
      assertThat(line).doesNotContain("\r");
      assertThat(M.readTree(line).path("jsonrpc").asText()).isEqualTo("2.0");
    });
  }
}
