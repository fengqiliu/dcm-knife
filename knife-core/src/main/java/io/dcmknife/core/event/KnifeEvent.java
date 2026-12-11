package io.dcmknife.core.event;

import java.time.Instant;
import java.util.Map;

/** 长时间运行命令推送的事件，例如 file_stored、association、progress。 */
public record KnifeEvent(String event, Instant ts, Map<String, Object> data) {

  public KnifeEvent {
    data = data == null ? Map.of() : data;
  }

  public static KnifeEvent of(String event, Map<String, Object> data) {
    return new KnifeEvent(event, Instant.now(), data);
  }
}
