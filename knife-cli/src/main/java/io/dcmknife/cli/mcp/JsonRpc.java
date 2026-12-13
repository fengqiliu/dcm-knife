package io.dcmknife.cli.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.PrintStream;
import java.io.UncheckedIOException;

/** JSON-RPC 2.0 消息的构造和按行写出（MCP stdio：每行一个 JSON，不含换行）。 */
final class JsonRpc {
  static final ObjectMapper MAPPER = new ObjectMapper();
  static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private final PrintStream out;

  JsonRpc(PrintStream out) {
    this.out = out;
  }

  static ObjectNode response(JsonNode id, JsonNode result) {
    ObjectNode msg = NODES.objectNode().put("jsonrpc", "2.0");
    msg.set("id", id == null ? NODES.nullNode() : id);
    msg.set("result", result);
    return msg;
  }

  static ObjectNode error(JsonNode id, int code, String message) {
    ObjectNode msg = NODES.objectNode().put("jsonrpc", "2.0");
    msg.set("id", id == null ? NODES.nullNode() : id);
    msg.putObject("error").put("code", code).put("message", message);
    return msg;
  }

  static ObjectNode notification(String method, JsonNode params) {
    ObjectNode msg = NODES.objectNode().put("jsonrpc", "2.0").put("method", method);
    msg.set("params", params);
    return msg;
  }

  static ObjectNode request(long id, String method, JsonNode params) {
    ObjectNode msg = NODES.objectNode().put("jsonrpc", "2.0").put("id", id).put("method", method);
    msg.set("params", params);
    return msg;
  }

  /** 写出一条消息。换行固定为 LF，不随平台变化。 */
  void send(JsonNode msg) {
    String line;
    try {
      line = MAPPER.writeValueAsString(msg);
    } catch (JsonProcessingException e) {
      throw new UncheckedIOException(e);
    }
    synchronized (out) {
      out.print(line);
      out.print('\n');
      out.flush();
    }
  }
}
