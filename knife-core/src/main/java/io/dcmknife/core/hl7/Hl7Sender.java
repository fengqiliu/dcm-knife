package io.dcmknife.core.hl7;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.ErrorClassifier;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.hl7.Hl7SendResult.Ack;
import io.dcmknife.core.hl7.Hl7SendResult.Item;
import io.dcmknife.core.hl7.Hl7SendResult.Outcome;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 用 MLLP 依次发送消息，收到应答后再发下一条。对方拒绝时继续；没有收到有效应答时停止，因为已无法确定对方的状态，
 * 也不自动重发，避免重复登记。
 */
public final class Hl7Sender {
  private static final String HINT = "核对对方 HL7 接口的 IP 和端口，并查看对方接口日志";
  private static final Set<String> PEER_ERRORS = Set.of(ErrorCode.PEER_CLOSED.name(),
      ErrorCode.CONNECTION_REFUSED.name(), ErrorCode.CONNECT_TIMEOUT.name());
  /** 已发出后停止：{@code STOPPED} 的默认提示是重新运行，会造成重复登记。 */
  private static final KnifeError STOPPED_WAITING = new KnifeError(ErrorCode.STOPPED.name(),
      "已按要求停止，消息已发出但没有等到应答", "先在对方系统核对是否已收到，不要直接重发");
  /** 第一条之后等这么久，看对方是否属于每条应答后就断开的接口；不是时后面只做即时检查。 */
  private static final Duration FIRST_CLOSE_CHECK = Duration.ofMillis(100);
  private static final Duration CLOSE_CHECK = Duration.ofMillis(1);

  private final Node target;
  private final Timeouts timeouts;
  private final StopSignal stop;
  /** 已收到应答的消息的控制 ID。 */
  private final Set<String> sentIds = new HashSet<>();
  private volatile Socket socket;
  private Mllp.Reader reader;
  private Duration closeCheck = FIRST_CLOSE_CHECK;

  /** 一条待发送的消息；{@code index} 是在文件中的序号，从 1 起。 */
  public record Outbound(String path, int index, byte[] message) {}

  private Hl7Sender(Node target, Timeouts timeouts, StopSignal stop) {
    this.target = target;
    this.timeouts = timeouts;
    this.stop = stop;
  }

  /** 读取全部文件；任何一个不合格都抛异常，此时还没有发送任何内容。 */
  public static List<Outbound> load(List<Path> files) {
    List<Outbound> out = new ArrayList<>();
    for (Path file : files) {
      List<byte[]> messages = Hl7Files.read(file);
      for (int i = 0; i < messages.size(); i++) {
        out.add(new Outbound(file.toString(), i + 1, messages.get(i)));
      }
    }
    return out;
  }

  /** 每条结束后发出 {@code progress {done, total, failed}} 事件。 */
  public static Hl7SendResult send(Node target, List<Outbound> messages, Timeouts timeouts, EventSink events,
      StopSignal stop) {
    var sender = new Hl7Sender(target, timeouts, stop);
    Runnable unbind = stop.onStop(sender::close);
    try {
      return sender.sendAll(messages, events);
    } finally {
      unbind.run();
      sender.close();
    }
  }

  private Hl7SendResult sendAll(List<Outbound> messages, EventSink events) {
    List<Item> items = new ArrayList<>();
    boolean halted = false;
    int failed = 0;
    for (Outbound m : messages) {
      Hl7Message parsed = Hl7Inspector.inspect(m.message());
      Item item = halted ? item(m, parsed, Outcome.NOT_SENT, null, null, 0) : sendOne(m, parsed);
      halted |= item.outcome() == Outcome.UNKNOWN || item.outcome() == Outcome.NOT_SENT;
      failed += item.outcome() == Outcome.ACCEPTED ? 0 : 1;
      items.add(item);
      events.emit(KnifeEvent.of("progress", Map.of("done", items.size(), "total", messages.size(), "failed", failed)));
    }
    return Hl7SendResult.of(target.host() + ":" + target.port(), items);
  }

  private Item sendOne(Outbound m, Hl7Message parsed) {
    long start = System.nanoTime();
    try {
      connect();
    } catch (IOException | RuntimeException e) {
      return item(m, parsed, Outcome.NOT_SENT, null, failure(e), elapsed(start));
    }
    String sentId = id(parsed.controlId());
    long deadline = System.nanoTime() + timeouts.responseMs() * 1_000_000L;
    Reply reply;
    try {
      write(m.message());
      do {
        byte[] raw = reader.read(Duration.ofNanos(deadline - System.nanoTime()));
        reply = raw == null ? null : Reply.of(raw);
      } while (reply != null && reply.controlId() != null && !reply.controlId().equals(sentId)
          && sentIds.contains(reply.controlId())); // 前面消息迟到的第二次应答
    } catch (SocketTimeoutException e) {
      return item(m, parsed, Outcome.UNKNOWN, null, stop.stopped() ? STOPPED_WAITING
          : ErrorCode.HL7_ACK_TIMEOUT.toError(null), elapsed(start));
    } catch (Mllp.TooLargeException | Mllp.UnframedException e) {
      return item(m, parsed, Outcome.UNKNOWN, null, ErrorCode.HL7_INVALID_ACK.toError(e.getMessage()),
          elapsed(start));
    } catch (IOException e) {
      return item(m, parsed, Outcome.UNKNOWN, null, stop.stopped() ? STOPPED_WAITING : failure(e), elapsed(start));
    }
    if (reply == null) {
      return item(m, parsed, Outcome.UNKNOWN, null, stop.stopped() ? STOPPED_WAITING
          : withHint(ErrorCode.PEER_CLOSED.toError("没有应答就断开，处理结果未知")), elapsed(start));
    }
    if (sentId != null) {
      sentIds.add(sentId);
    }
    return answered(m, parsed, reply, elapsed(start));
  }

  /** 收到的应答；不是 HL7 时 {@code message} 为 null。 */
  private record Reply(Hl7Message message, String controlId) {
    static Reply of(byte[] raw) {
      try {
        Hl7Message message = Hl7Inspector.inspect(Hl7Files.split(raw).getFirst());
        return new Reply(message, id(message.value("MSA-2").orElse(null)));
      } catch (KnifeException e) {
        return new Reply(null, null);
      }
    }
  }

  private static String id(String controlId) {
    return controlId == null || controlId.isBlank() ? null : controlId.strip();
  }

  private static Item answered(Outbound m, Hl7Message parsed, Reply reply, long ms) {
    Hl7Message message = reply.message();
    if (message == null) {
      return item(m, parsed, Outcome.UNKNOWN, null, ErrorCode.HL7_INVALID_ACK.toError("应答不是 HL7 消息"), ms);
    }
    String code = message.value("MSA-1").map(String::strip).orElse("");
    if (!AckCodes.known(code)) {
      return item(m, parsed, Outcome.UNKNOWN, null, ErrorCode.HL7_INVALID_ACK.toError(
          code.isEmpty() ? "应答中没有 MSA-1 应答代码" : "MSA-1 不是有效的应答代码"), ms);
    }
    var ack = new Ack(code, AckCodes.messageZh(code), message);
    String sentId = id(parsed.controlId());
    if (sentId != null && !sentId.equals(reply.controlId())) {
      return item(m, parsed, Outcome.UNKNOWN, ack,
          ErrorCode.HL7_INVALID_ACK.toError("应答的 MSA-2 与发出的 MSH-10 不一致"), ms);
    }
    return AckCodes.accepted(code) ? item(m, parsed, Outcome.ACCEPTED, ack, null, ms)
        : item(m, parsed, Outcome.REJECTED, ack, ErrorCode.HL7_REJECTED.toError(code + " " + ack.messageZh()), ms);
  }

  /** 首次连接；对方在上一条应答后已断开时重新连接（下一条还没有发出，不会重复）。 */
  private void connect() throws IOException {
    if (socket != null) {
      if (!reader.closedByPeer(closeCheck)) {
        closeCheck = CLOSE_CHECK;
        return;
      }
      closeCheck = FIRST_CLOSE_CHECK;
      close();
    }
    var next = new Socket();
    socket = next;
    if (stop.stopped()) {
      throw new KnifeException(ErrorCode.STOPPED, null);
    }
    var address = new InetSocketAddress(target.host(), target.port());
    if (address.isUnresolved()) {
      throw new UnknownHostException(target.host());
    }
    next.connect(address, timeouts.connectMs());
    next.setTcpNoDelay(true);
    reader = new Mllp.Reader(next, Hl7Files.MAX_BYTES);
  }

  /** 对方不读数据时写入会一直阻塞，到应答时限后关闭连接使其结束。 */
  private void write(byte[] message) throws IOException {
    var done = new CompletableFuture<Void>();
    Socket current = socket;
    done.orTimeout(timeouts.responseMs(), TimeUnit.MILLISECONDS).whenComplete((v, timeout) -> {
      if (timeout != null) {
        closeQuietly(current);
      }
    });
    try {
      Mllp.write(current.getOutputStream(), message);
    } catch (IOException e) {
      if (done.isCompletedExceptionally()) {
        throw new SocketTimeoutException("对方没有在时限内接收消息");
      }
      throw e;
    } finally {
      done.complete(null);
    }
  }

  private KnifeError failure(Exception e) {
    return stop.stopped() ? ErrorCode.STOPPED.toError(null) : withHint(ErrorClassifier.classify(e));
  }

  /** 这几个错误码的默认提示说的是 PACS 和 AE Title，换成 HL7 的说法。 */
  private static KnifeError withHint(KnifeError e) {
    return PEER_ERRORS.contains(e.code()) ? new KnifeError(e.code(), e.message(), HINT) : e;
  }

  private static Item item(Outbound m, Hl7Message parsed, Outcome outcome, Ack ack, KnifeError error, long ms) {
    return new Item(m.path(), m.index(), parsed.type(), parsed.controlId(), outcome, ack, error, ms);
  }

  private static long elapsed(long start) {
    return (System.nanoTime() - start) / 1_000_000;
  }

  private void close() {
    closeQuietly(socket);
  }

  private static void closeQuietly(Socket s) {
    if (s != null) {
      try {
        s.close();
      } catch (IOException e) {
        // 关闭失败时没有可做的
      }
    }
  }
}
