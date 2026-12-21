package io.dcmknife.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dcmknife.cli.mcp.CommandTools.ToolSpec;
import io.dcmknife.core.event.StopSignal;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 把模拟服务端（scp store、mwl、qr、hl7）作为后台任务：{@code scp_<类型>_start|status|stop}。start 在后台线程中以
 * {@code --format jsonl} 运行对应命令，事件进入内存缓冲（最近 200 条）；每种类型同一时间只允许一个实例。
 */
final class BackgroundServices {
  static final int EVENT_LIMIT = 200;
  static final long STOP_WAIT_SECONDS = 30;

  /** stop 的等待上限：30 秒；scp store 带 commit_delay（--commit-delay）时再加上它（回报要等延迟结束后才发）。 */
  static long stopWaitSeconds(JsonNode arguments) {
    JsonNode delay = arguments == null ? null : arguments.get("commit_delay");
    long extra = 0;
    if (delay != null && delay.isNumber()) {
      extra = delay.asLong();
    } else if (delay != null && delay.isTextual()) {
      try {
        extra = Long.parseLong(delay.asText().strip());
      } catch (NumberFormatException e) {
        extra = 0;
      }
    }
    return STOP_WAIT_SECONDS + Math.max(0, extra);
  }
  private static final long START_WAIT_SECONDS = 10;
  private static final List<String> TYPES = List.of("store", "mwl", "qr", "hl7");

  private final CommandTools tools;
  private final Map<String, ToolSpec> specs = new LinkedHashMap<>();
  private final Map<String, Service> services = new LinkedHashMap<>();

  /** 一个正在运行或已结束的服务实例。 */
  private final class Service {
    final StopSignal stop = new StopSignal();
    final Deque<ObjectNode> events = new ArrayDeque<>();
    final CompletableFuture<Integer> started = new CompletableFuture<>();
    final CompletableFuture<ObjectNode> finished = new CompletableFuture<>();
    /** stop 和 closeAll 的等待上限（秒）。 */
    long stopWaitSeconds = STOP_WAIT_SECONDS;
    long total;
    /** 是否有事件在接收时被遮蔽过；status 据此在 _meta 中标记。 */
    boolean masked;

    synchronized void onLine(String line) {
      JsonNode node;
      try {
        node = JsonRpc.MAPPER.readTree(line);
      } catch (IOException e) {
        return;
      }
      if (!(node instanceof ObjectNode event) || "result".equals(event.path("event").asText())) {
        return;
      }
      if ("scp_started".equals(event.path("event").asText())) {
        started.complete(event.path("port").asInt());
      }
      if (!tools.allowPhi && PhiMasker.mask(event)) {
        masked = true;
      }
      events.addLast(event);
      total++;
      while (events.size() > EVENT_LIMIT) {
        events.removeFirst();
      }
    }

    synchronized ObjectNode status() {
      ObjectNode s = JsonRpc.NODES.objectNode().put("running", !finished.isDone());
      Integer port = started.getNow(null);
      if (port != null) {
        s.put("port", port);
      }
      ArrayNode list = s.putArray("events");
      events.forEach(list::add);
      s.put("truncated", total > EVENT_LIMIT);
      ObjectNode result = finished.getNow(null);
      if (result != null) {
        s.set("result", result);
      }
      return s;
    }
  }

  BackgroundServices(CommandTools tools) {
    this.tools = tools;
    for (ToolSpec spec : CommandTools.allSpecs()) {
      if (spec.path().size() == 2 && spec.command().equals("scp") && TYPES.contains(spec.path().get(1))) {
        specs.put(spec.path().get(1), spec);
      }
    }
  }

  List<ObjectNode> list() {
    List<ObjectNode> out = new ArrayList<>();
    for (var e : specs.entrySet()) {
      String type = e.getKey();
      ToolSpec spec = e.getValue();
      ObjectNode start = tools.definition(spec, "scp_" + type + "_start");
      start.put("description", spec.description() + "。在后台启动，立即返回监听端口；用 scp_" + type
          + "_status 查看事件，scp_" + type + "_stop 停止并取得汇总");
      start.set("outputSchema", statusSchema(type));
      out.add(start);
      ObjectNode status = JsonRpc.NODES.objectNode().put("name", "scp_" + type + "_status")
          .put("description", "查看后台 scp " + type + " 是否在运行、监听端口、最近 " + EVENT_LIMIT
              + " 条事件和结束后的汇总");
      status.set("inputSchema", emptyInput());
      status.set("outputSchema", statusSchema(type));
      out.add(status);
      ObjectNode stop = JsonRpc.NODES.objectNode().put("name", "scp_" + type + "_stop")
          .put("description", "停止后台 scp " + type + "，等待并返回汇总结果（最长 " + STOP_WAIT_SECONDS + " 秒）");
      stop.set("inputSchema", emptyInput());
      stop.set("outputSchema", tools.outputSchema("scp"));
      out.add(stop);
    }
    return out;
  }

  private static ObjectNode emptyInput() {
    ObjectNode s = JsonRpc.NODES.objectNode().put("type", "object");
    s.putObject("properties");
    s.put("additionalProperties", false);
    return s;
  }

  private ObjectNode statusSchema(String type) {
    ObjectNode s = JsonRpc.NODES.objectNode().put("type", "object");
    ObjectNode p = s.putObject("properties");
    p.putObject("running").put("type", "boolean");
    p.putObject("port").put("type", "integer");
    p.putObject("events").put("type", "array").putObject("items").put("type", "object");
    p.putObject("truncated").put("type", "boolean");
    p.putObject("result").put("type", "object").put("description", "服务结束后的外层结果（与 scp " + type
        + " --format json 相同）；启动或查询失败时为含 error 的外层结构");
    s.putArray("required").add("running");
    return s;
  }

  /** 名字属于后台服务工具时处理并返回结果，否则返回空。 */
  Optional<ToolResult> call(String name, JsonNode arguments) {
    if (!name.startsWith("scp_")) {
      return Optional.empty();
    }
    String[] parts = name.split("_");
    if (parts.length != 3 || !specs.containsKey(parts[1])) {
      return Optional.empty();
    }
    String type = parts[1];
    return switch (parts[2]) {
      case "start" -> Optional.of(start(type, arguments));
      case "status" -> Optional.of(status(type, arguments));
      case "stop" -> Optional.of(stop(type, arguments));
      default -> Optional.empty();
    };
  }

  private ToolResult start(String type, JsonNode arguments) {
    ToolSpec spec = specs.get(type);
    Service service;
    synchronized (this) {
      Service current = services.get(type);
      if (current != null && !current.finished.isDone()) {
        return failed(true, CommandTools.failure("scp", "scp " + type + " 已在运行；先用 scp_" + type
            + "_stop 停止"));
      }
      List<String> argv;
      try {
        argv = tools.argv(spec, arguments, "jsonl");
      } catch (CommandTools.InvalidArgument e) {
        return failed(running(current), CommandTools.failure("scp", e.getMessage()));
      }
      Optional<String> denied = tools.guards.check(spec, arguments);
      if (denied.isPresent()) {
        return failed(running(current), CommandTools.failure("scp", denied.get()));
      }
      service = new Service();
      service.stopWaitSeconds = stopWaitSeconds(arguments);
      services.put(type, service);
      Service s = service;
      Thread t = new Thread(() -> {
        try {
          s.finished.complete(tools.execute(argv, s.stop, s::onLine));
        } catch (RuntimeException e) {
          s.finished.complete(CommandTools.failure("scp", io.dcmknife.core.result.ErrorCode.INTERNAL_ERROR,
              String.valueOf(e.getMessage())));
        } finally {
          s.started.complete(null);
        }
      }, "dcmknife-mcp-scp-" + type);
      t.setDaemon(true);
      t.start();
    }
    try {
      service.started.get(START_WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException e) {
      // 仍未启动：照常返回当前状态
    }
    ObjectNode done = service.finished.getNow(null);
    if (done != null && !done.path("ok").asBoolean(false)) {
      return failed(false, done.deepCopy());
    }
    return masked(service);
  }

  private ToolResult status(String type, JsonNode arguments) {
    Service s;
    synchronized (this) {
      s = services.get(type);
    }
    if (arguments.size() > 0) {
      return failed(running(s), CommandTools.failure("scp", "scp_" + type + "_status 不接受参数"));
    }
    if (s == null) {
      ObjectNode none = JsonRpc.NODES.objectNode().put("running", false);
      none.putArray("events");
      none.put("truncated", false);
      return new ToolResult(none, false, null);
    }
    return masked(s);
  }

  private ToolResult stop(String type, JsonNode arguments) {
    if (arguments.size() > 0) {
      return tools.result(CommandTools.failure("scp", "scp_" + type + "_stop 不接受参数"));
    }
    Service s;
    synchronized (this) {
      s = services.get(type);
    }
    if (s == null) {
      return tools.result(CommandTools.failure("scp", "scp " + type + " 未在运行"));
    }
    if (s.finished.isDone() && s.stop.stopped()) {
      return tools.result(CommandTools.failure("scp", "scp " + type + " 未在运行"));
    }
    s.stop.stop();
    try {
      return tools.result(s.finished.get(s.stopWaitSeconds, TimeUnit.SECONDS).deepCopy());
    } catch (TimeoutException e) {
      return tools.result(CommandTools.failure("scp", io.dcmknife.core.result.ErrorCode.INTERNAL_ERROR,
          "scp " + type + " 在 " + s.stopWaitSeconds + " 秒内没有停止"));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new McpError(McpError.INTERNAL_ERROR, "等待停止时被中断");
    } catch (ExecutionException e) {
      throw new McpError(McpError.INTERNAL_ERROR, String.valueOf(e.getCause()));
    }
  }

  private static boolean running(Service s) {
    return s != null && !s.finished.isDone();
  }

  /**
   * start、status 失败时的结果，与它们声明的 outputSchema 一致：{@code running} 为该类型服务当前是否在运行，
   * {@code result} 为命令外层结构（含 error），isError 为真。
   */
  private ToolResult failed(boolean running, ObjectNode envelope) {
    ToolResult inner = tools.result(envelope);
    ObjectNode wrapped = JsonRpc.NODES.objectNode().put("running", running);
    wrapped.set("result", inner.structured());
    return new ToolResult(wrapped, true, inner.meta());
  }

  private ToolResult masked(Service service) {
    ObjectNode copy;
    boolean maskedBefore;
    synchronized (service) {
      copy = service.status().deepCopy();
      maskedBefore = service.masked;
    }
    boolean maskedNow = !tools.allowPhi && PhiMasker.mask(copy);
    ObjectNode meta = maskedBefore || maskedNow ? CommandTools.maskedMeta() : null;
    boolean error = copy.has("ok") && !copy.path("ok").asBoolean(false);
    return new ToolResult(copy, error, meta);
  }

  /** 停止全部后台服务并等待结束（最长 30 秒，有 --commit-delay 时再加上它）。 */
  void closeAll() {
    List<Service> running;
    synchronized (this) {
      running = services.values().stream().filter(s -> !s.finished.isDone()).toList();
    }
    running.forEach(s -> s.stop.stop());
    long wait = running.stream().mapToLong(s -> s.stopWaitSeconds).max().orElse(STOP_WAIT_SECONDS);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(wait);
    for (Service s : running) {
      try {
        s.finished.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (ExecutionException | TimeoutException e) {
        // 继续停止其他服务
      }
    }
  }
}
