package io.dcmknife.cli.output;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import java.io.PrintStream;
import java.util.Map;

/** jsonl 模式：每个事件一行 JSON 写到 stdout，形如 {@code {"event":..,"ts":..,...数据字段}}。 */
public final class JsonlEventSink implements EventSink {
  private final PrintStream out;

  public JsonlEventSink(PrintStream utf8Out) {
    this.out = utf8Out;
  }

  @Override
  public void emit(KnifeEvent e) {
    ObjectNode node = Json.MAPPER.createObjectNode();
    node.put("event", e.event());
    node.set("ts", Json.MAPPER.valueToTree(e.ts()));
    for (Map.Entry<String, Object> entry : e.data().entrySet()) {
      String key = entry.getKey();
      if (entry.getValue() != null && !node.has(key)) {
        node.set(key, Json.MAPPER.valueToTree(entry.getValue()));
      }
    }
    try {
      String line = Json.MAPPER.writeValueAsString(node);
      synchronized (out) {
        out.println(line);
        out.flush();
      }
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException(ex);
    }
  }
}
