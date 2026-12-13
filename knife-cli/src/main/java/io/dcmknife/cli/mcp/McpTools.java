package io.dcmknife.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

/** MCP 服务提供的工具集合。{@link #call} 在单个执行线程上串行调用（{@link #concurrent} 为真的工具除外）。 */
public interface McpTools {
  /** tools/list 中的工具定义（name、description、inputSchema、outputSchema）。 */
  List<ObjectNode> list();

  /**
   * 执行一个工具。未知工具或参数结构错误时抛出 {@link McpError}（作为 JSON-RPC 错误返回）；命令本身失败时返回
   * {@code isError} 为真的结果。
   */
  ToolResult call(String name, JsonNode arguments, CallContext ctx);

  /** 是否可以不经串行执行线程、与正在执行的调用并发处理（只用于很快返回、不依赖前台命令的工具）。 */
  default boolean concurrent(String name) {
    return false;
  }

  /** 服务退出时调用，例如停止后台服务。 */
  default void close() {}
}
