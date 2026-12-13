package io.dcmknife.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dcmknife.core.event.StopSignal;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * stdio 上的最小 MCP 服务：initialize、ping、tools/list、tools/call、notifications/cancelled，以及服务端发起的
 * elicitation/create。读线程只做解析与分发；tools/call 在单个执行线程上逐个执行，只有工具集合标为并发的工具
 * （后台服务的 status、stop）在另外的线程上立即执行，不排在前台命令之后。
 */
public final class McpServer {
  /** 支持的协议版本，最新的在前。 */
  public static final List<String> SUPPORTED_VERSIONS =
      List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");

  private static final long STOP_WAIT_SECONDS = 30;
  /** 等待人回答确认请求的最长时间；超时按取消处理。 */
  static final Duration ELICITATION_TIMEOUT = Duration.ofMinutes(10);

  private final InputStream in;
  private final JsonRpc rpc;
  private final McpTools tools;
  private final McpOptions options;
  private final Duration elicitationTimeout;
  private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "dcmknife-mcp-call");
    t.setDaemon(true);
    return t;
  });
  private final ExecutorService concurrent = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "dcmknife-mcp-concurrent");
    t.setDaemon(true);
    return t;
  });
  /** 排队中或执行中的 tools/call，按请求 id。 */
  private final Map<JsonNode, Call> calls = new ConcurrentHashMap<>();
  /** 服务端发出、尚未收到回答的请求。 */
  private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
  private final AtomicLong nextId = new AtomicLong();
  private volatile boolean elicitationSupported;
  private volatile boolean closed;

  private static final class Call {
    final StopSignal stop = new StopSignal();
    volatile boolean cancelled;
    volatile Future<?> future;
  }

  public McpServer(InputStream in, PrintStream out, McpTools tools, McpOptions options) {
    this(in, out, tools, options, ELICITATION_TIMEOUT);
  }

  McpServer(InputStream in, PrintStream out, McpTools tools, McpOptions options, Duration elicitationTimeout) {
    this.elicitationTimeout = elicitationTimeout;
    this.in = in;
    this.rpc = new JsonRpc(out);
    this.tools = tools;
    this.options = options;
  }

  /** 处理消息直到输入结束，然后停止进行中的调用、关闭工具，返回 0。 */
  public int serve() {
    try (var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (!line.isBlank()) {
          handleLine(line);
        }
      }
    } catch (IOException e) {
      // 输入断开，按结束处理
    } finally {
      shutdown();
    }
    return 0;
  }

  private void handleLine(String line) {
    JsonNode msg;
    try {
      msg = JsonRpc.MAPPER.readTree(line);
    } catch (IOException e) {
      rpc.send(JsonRpc.error(null, McpError.PARSE_ERROR, "无法解析的 JSON"));
      return;
    }
    if (msg == null || !msg.isObject()) {
      rpc.send(JsonRpc.error(null, McpError.INVALID_REQUEST, "消息必须是 JSON 对象"));
      return;
    }
    JsonNode id = msg.get("id");
    JsonNode method = msg.get("method");
    if (method == null) {
      if (id != null && (msg.has("result") || msg.has("error"))) {
        onResponse(id, msg);
      } else {
        rpc.send(JsonRpc.error(id, McpError.INVALID_REQUEST, "缺少 method"));
      }
      return;
    }
    if (!method.isTextual()) {
      rpc.send(JsonRpc.error(id, McpError.INVALID_REQUEST, "method 必须是字符串"));
      return;
    }
    JsonNode params = msg.path("params");
    if (id == null || id.isNull()) {
      onNotification(method.asText(), params);
      return;
    }
    try {
      switch (method.asText()) {
        case "initialize" -> rpc.send(JsonRpc.response(id, initialize(params)));
        case "ping" -> rpc.send(JsonRpc.response(id, JsonRpc.NODES.objectNode()));
        case "tools/list" -> rpc.send(JsonRpc.response(id, toolsList()));
        case "tools/call" -> submitCall(id, params);
        default -> rpc.send(JsonRpc.error(id, McpError.METHOD_NOT_FOUND, "不支持的方法：" + method.asText()));
      }
    } catch (McpError e) {
      rpc.send(JsonRpc.error(id, e.code(), e.getMessage()));
    } catch (RuntimeException e) {
      rpc.send(JsonRpc.error(id, McpError.INTERNAL_ERROR, String.valueOf(e.getMessage())));
    }
  }

  private ObjectNode initialize(JsonNode params) {
    String requested = params.path("protocolVersion").asText("");
    String version = SUPPORTED_VERSIONS.contains(requested) ? requested : SUPPORTED_VERSIONS.getFirst();
    elicitationSupported = params.path("capabilities").has("elicitation");
    ObjectNode result = JsonRpc.NODES.objectNode().put("protocolVersion", version);
    result.putObject("capabilities").putObject("tools").put("listChanged", false);
    result.putObject("serverInfo").put("name", "dcmknife").put("version", options.version());
    if (options.instructions() != null) {
      result.put("instructions", options.instructions());
    }
    return result;
  }

  private ObjectNode toolsList() {
    ObjectNode result = JsonRpc.NODES.objectNode();
    ArrayNode list = result.putArray("tools");
    tools.list().forEach(list::add);
    return result;
  }

  private void onNotification(String method, JsonNode params) {
    if ("notifications/cancelled".equals(method)) {
      Call call = calls.remove(params.path("requestId"));
      if (call != null) {
        call.cancelled = true;
        Future<?> f = call.future;
        if (f != null) {
          f.cancel(false);
        }
        call.stop.stop();
      }
    }
    // 其他通知（initialized 等）无需处理
  }

  private void onResponse(JsonNode id, JsonNode msg) {
    CompletableFuture<JsonNode> f = id.canConvertToLong() ? pending.remove(id.asLong()) : null;
    if (f != null) {
      f.complete(msg);
    }
  }

  private void submitCall(JsonNode id, JsonNode params) {
    JsonNode name = params.get("name");
    if (name == null || !name.isTextual()) {
      throw new McpError(McpError.INVALID_PARAMS, "tools/call 缺少工具名 name");
    }
    JsonNode arguments = params.path("arguments");
    if (arguments.isMissingNode() || arguments.isNull()) {
      arguments = JsonRpc.NODES.objectNode();
    }
    if (!arguments.isObject()) {
      throw new McpError(McpError.INVALID_PARAMS, "arguments 必须是对象");
    }
    if (calls.containsKey(id)) {
      throw new McpError(McpError.INVALID_REQUEST, "请求 id 重复：" + id);
    }
    JsonNode token = params.path("_meta").get("progressToken");
    Call call = new Call();
    calls.put(id, call);
    JsonNode args = arguments;
    ExecutorService target = tools.concurrent(name.asText()) ? concurrent : executor;
    call.future = target.submit(() -> run(id, name.asText(), args, token, call));
  }

  private void run(JsonNode id, String name, JsonNode arguments, JsonNode token, Call call) {
    try {
      if (call.cancelled) {
        return;
      }
      var ctx = new CallContext(call.stop, progress(token), elicitation(call));
      ToolResult r = tools.call(name, arguments, ctx);
      if (!call.cancelled) {
        rpc.send(JsonRpc.response(id, toResult(r)));
      }
    } catch (McpError e) {
      if (!call.cancelled) {
        rpc.send(JsonRpc.error(id, e.code(), e.getMessage()));
      }
    } catch (RuntimeException e) {
      if (!call.cancelled) {
        rpc.send(JsonRpc.error(id, McpError.INTERNAL_ERROR, String.valueOf(e.getMessage())));
      }
    } finally {
      calls.remove(id, call);
    }
  }

  static ObjectNode toResult(ToolResult r) {
    ObjectNode result = JsonRpc.NODES.objectNode();
    result.putArray("content").addObject().put("type", "text").put("text", r.structured().toString());
    result.set("structuredContent", r.structured());
    result.put("isError", r.isError());
    if (r.meta() != null && !r.meta().isEmpty()) {
      result.set("_meta", r.meta());
    }
    return result;
  }

  private CallContext.Progress progress(JsonNode token) {
    if (token == null || token.isNull()) {
      return CallContext.Progress.NONE;
    }
    return (progress, total, message) -> {
      ObjectNode p = JsonRpc.NODES.objectNode();
      p.set("progressToken", token);
      p.put("progress", progress);
      if (total != null) {
        p.put("total", total);
      }
      if (message != null) {
        p.put("message", message);
      }
      rpc.send(JsonRpc.notification("notifications/progress", p));
    };
  }

  private CallContext.Elicitation elicitation(Call call) {
    if (!elicitationSupported) {
      return CallContext.Elicitation.UNSUPPORTED;
    }
    return new CallContext.Elicitation() {
      @Override
      public boolean supported() {
        return true;
      }

      @Override
      public JsonNode ask(String message, ObjectNode requestedSchema) {
        long id = nextId.incrementAndGet();
        var answer = new CompletableFuture<JsonNode>();
        pending.put(id, answer);
        ObjectNode params = JsonRpc.NODES.objectNode().put("message", message);
        params.set("requestedSchema", requestedSchema);
        rpc.send(JsonRpc.request(id, "elicitation/create", params));
        long deadline = System.nanoTime() + elicitationTimeout.toNanos();
        try {
          while (true) {
            try {
              JsonNode msg = answer.get(100, TimeUnit.MILLISECONDS);
              JsonNode result = msg.get("result");
              return result != null && result.isObject() ? result : cancelAnswer();
            } catch (TimeoutException e) {
              // 调用被取消、服务退出或超过等待上限（默认 10 分钟）都按取消处理，返回原来的确认错误
              if (call.stop.stopped() || closed || System.nanoTime() - deadline >= 0) {
                return cancelAnswer();
              }
            }
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return cancelAnswer();
        } catch (ExecutionException e) {
          return cancelAnswer();
        } finally {
          pending.remove(id);
        }
      }
    };
  }

  private static ObjectNode cancelAnswer() {
    return JsonRpc.NODES.objectNode().put("action", "cancel");
  }

  private void shutdown() {
    closed = true;
    for (Call call : calls.values()) {
      call.cancelled = true;
      call.stop.stop();
    }
    calls.clear();
    executor.shutdown();
    concurrent.shutdown();
    try {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STOP_WAIT_SECONDS);
      executor.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS);
      concurrent.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    tools.close();
  }
}
