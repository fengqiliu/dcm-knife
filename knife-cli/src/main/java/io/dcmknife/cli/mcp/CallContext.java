package io.dcmknife.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dcmknife.core.event.StopSignal;

/**
 * 一次工具调用可用的服务端能力。
 *
 * @param stop 收到 notifications/cancelled 时触发
 * @param progress 请求带 progressToken 时发送 notifications/progress，否则什么也不做
 * @param elicitation 向人发起确认请求
 */
public record CallContext(StopSignal stop, Progress progress, Elicitation elicitation) {

  /** 进度回调。 */
  @FunctionalInterface
  public interface Progress {
    Progress NONE = (progress, total, message) -> { };

    /** @param total 未知时为 null */
    void report(double progress, Double total, String message);

    /** 请求是否带了 progressToken。 */
    default boolean enabled() {
      return this != NONE;
    }
  }

  /** elicitation/create 请求。 */
  public interface Elicitation {
    Elicitation UNSUPPORTED = new Elicitation() {
      @Override
      public boolean supported() {
        return false;
      }

      @Override
      public JsonNode ask(String message, ObjectNode requestedSchema) {
        throw new IllegalStateException("客户端不支持 elicitation");
      }
    };

    /** 客户端在 initialize 中声明了 elicitation 能力。 */
    boolean supported();

    /**
     * 发出请求并等待回答，返回结果对象（{@code action}，以及 accept 时的 {@code content}）。调用被取消或客户端
     * 返回错误、连接断开时返回 {@code {"action":"cancel"}}。
     */
    JsonNode ask(String message, ObjectNode requestedSchema);
  }
}
