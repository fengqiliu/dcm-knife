package io.dcmknife.core.event;

/** 事件接收方。core 只负责推送，渲染由 CLI 决定。 */
@FunctionalInterface
public interface EventSink {
  EventSink NOOP = e -> {};

  void emit(KnifeEvent e);
}
