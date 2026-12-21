package io.dcmknife.core.hl7;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * 发送结果，每条消息一项。
 *
 * @param target {@code 主机:端口}
 * @param unknown 已发出但没有收到有效应答的消息数：对方可能已处理，不应直接重发
 */
public record Hl7SendResult(String target, int total, int accepted, int rejected, int unknown, int notSent,
    List<Item> items) {

  public enum Outcome { ACCEPTED, REJECTED, UNKNOWN, NOT_SENT }

  /**
   * 一条消息的结果。
   *
   * @param index 在文件中的序号，从 1 起
   * @param ack 收到并能解析的应答，否则为 null
   * @param error 未成功的原因；因前面的消息失败而没有发送时为 null
   */
  public record Item(String path, int index, String type, String controlId, Outcome outcome, Ack ack,
      KnifeError error, long elapsedMs) {}

  /** 应答；{@code message} 是完整的应答消息（含 MSA-3、ERR）。 */
  public record Ack(String code, String messageZh, Hl7Message message) {}

  static Hl7SendResult of(String target, List<Item> items) {
    return new Hl7SendResult(target, items.size(), count(items, Outcome.ACCEPTED), count(items, Outcome.REJECTED),
        count(items, Outcome.UNKNOWN), count(items, Outcome.NOT_SENT), List.copyOf(items));
  }

  private static int count(List<Item> items, Outcome outcome) {
    return (int) items.stream().filter(i -> i.outcome() == outcome).count();
  }

  /**
   * 整次发送的错误，全部成功时为空。“结果未知”优先，因为它决定了能不能重发；其次是手动停止；否则为第一条未成功消息的错误。
   */
  public Optional<KnifeError> error() {
    return first(i -> i.outcome() == Outcome.UNKNOWN)
        .or(() -> first(i -> i.error() != null && ErrorCode.STOPPED.name().equals(i.error().code())))
        .or(() -> first(i -> true));
  }

  private Optional<KnifeError> first(Predicate<Item> filter) {
    return items.stream().filter(filter).map(Item::error).filter(Objects::nonNull).findFirst();
  }
}
