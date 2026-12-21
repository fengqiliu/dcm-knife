package io.dcmknife.core.hl7;

import io.dcmknife.core.dicom.FileWriteSupport;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.hl7.Hl7Message.Finding;
import io.dcmknife.core.hl7.Hl7ReceiverOptions.AckMode;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.result.WarningCodes;
import io.dcmknife.core.scp.ScpSummary;
import io.dcmknife.core.scp.Startable;
import java.io.EOFException;
import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * HL7 模拟接收端：每条消息先原样保存，再按设置应答。事件和日志只含消息头中的类型、控制 ID，不含消息正文。
 *
 * <p>事件：{@code scp_started}；每条消息一个 {@code hl7_received}，在应答之后发出，这样按消息数自动退出时对方已拿到应答；
 * 每个连接结束时一个 {@code hl7_connection}；消息迟迟没有收完时发一次 {@code warning}。汇总中连接数记为 {@code associations}，已保存的消息数记为 {@code filesStored}。
 */
public final class Hl7Receiver implements Startable {
  private static final Logger LOG = LoggerFactory.getLogger(Hl7Receiver.class);
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
  private static final int MAX_ID_LENGTH = 40;
  private static final long STOP_GRACE_MS = 3_000;
  private static final long CLOSE_GRACE_MS = 1_000;
  private static final Duration STALL_WARNING = Duration.ofSeconds(30);

  private final Duration stallWarning;
  private final Hl7ReceiverOptions options;
  private final EventSink events;
  private final Set<Socket> open = ConcurrentHashMap.newKeySet();
  private final AtomicInteger processing = new AtomicInteger();
  private final AtomicInteger connections = new AtomicInteger();
  private final AtomicInteger saved = new AtomicInteger();
  private final AtomicInteger failures = new AtomicInteger();
  private final AtomicLong sequence = new AtomicLong();
  private final CountDownLatch stopping = new CountDownLatch(1);
  private volatile ServerSocket server;
  private volatile int port;
  private long startNanos;

  public Hl7Receiver(Hl7ReceiverOptions options, EventSink events) {
    this(options, events, STALL_WARNING);
  }

  /** @param stallWarning 收到内容后这么久仍没有收完一条消息时提醒；测试中缩短 */
  Hl7Receiver(Hl7ReceiverOptions options, EventSink events, Duration stallWarning) {
    this.stallWarning = stallWarning;
    this.options = options;
    this.events = events;
  }

  @Override
  public int port() {
    return port;
  }

  @Override
  public boolean busy() {
    return processing.get() > 0;
  }

  @Override
  public void start() {
    String address = options.bindHost() + ":" + options.port();
    try {
      Files.createDirectories(options.dir());
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法创建目录 " + options.dir(), e);
    }
    try {
      server = new ServerSocket();
      server.bind(new InetSocketAddress(options.bindHost(), options.port()));
    } catch (IOException e) {
      close(server);
      if (e instanceof BindException) {
        throw new KnifeException(ErrorCode.PORT_IN_USE, address, e);
      }
      throw new KnifeException(ErrorCode.IO_ERROR, "无法监听 " + address + "：" + e.getMessage(), e);
    }
    port = server.getLocalPort();
    startNanos = System.nanoTime();
    events.emit(KnifeEvent.of("scp_started", data("aet", options.aet(), "host", options.bindHost(), "port", port,
        "dir", options.dir().toString())));
    Thread.ofVirtual().name("dcmknife-hl7-accept").start(this::accept);
  }

  /** 停止监听，中断应答延迟，等正在处理的消息收尾，再关闭全部连接。 */
  @Override
  public void stop() {
    stopping.countDown();
    close(server);
    await(() -> processing.get() == 0, STOP_GRACE_MS);
    open.forEach(Hl7Receiver::close);
    await(open::isEmpty, CLOSE_GRACE_MS);
  }

  @Override
  public ScpSummary summary() {
    long ms = startNanos == 0 ? 0 : (System.nanoTime() - startNanos) / 1_000_000;
    return new ScpSummary(options.aet(), port, connections.get(), saved.get(), failures.get(), ms, null, null);
  }

  private boolean stopped() {
    return stopping.getCount() == 0;
  }

  private void accept() {
    while (!stopped()) {
      try {
        Socket socket = server.accept();
        open.add(socket);
        if (stopped()) {
          close(socket);
        }
        Thread.ofVirtual().name("dcmknife-hl7").start(() -> serve(socket));
      } catch (IOException e) {
        if (!stopped()) {
          LOG.warn("接受 HL7 连接失败：{}", e.getMessage());
          pause(100);
        }
      }
    }
  }

  private void serve(Socket socket) {
    long start = System.nanoTime();
    String remote = socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
    int messages = 0;
    KnifeError error = null;
    boolean incomplete = false;
    try {
      socket.setTcpNoDelay(true);
      var reader = new Mllp.Reader(socket, Hl7Files.MAX_BYTES);
      reader.onStall(stallWarning, () -> {
        var w = WarningCodes.HL7_INCOMPLETE_MESSAGE.toWarning("来自 " + remote + "，"
            + (reader.started() ? "没有 MLLP 结束符 0x1C" : "没有 MLLP 开始符 0x0B"));
        events.emit(KnifeEvent.of("warning", data("code", w.code(), "message", w.message(), "hint", w.hint())));
      });
      byte[] message;
      while (!stopped() && (message = reader.read(null)) != null) {
        messages++;
        processing.incrementAndGet();
        try {
          receive(socket, remote, message);
        } finally {
          processing.decrementAndGet();
        }
      }
    } catch (Mllp.TooLargeException e) {
      error = ErrorCode.INVALID_ARGUMENT.toError(e.getMessage() + "，已断开连接");
    } catch (EOFException e) {
      incomplete = true;
      error = new KnifeError(ErrorCode.PEER_CLOSED.name(), "消息没有收完连接就结束了，没有 MLLP 结束符 0x1C", "查看对方接口日志");
    } catch (Mllp.UnframedException e) {
      incomplete = true;
      error = new KnifeError(ErrorCode.NOT_HL7.name(), e.getMessage() + "，对方没有按 MLLP 封包", "请对方按 MLLP 发送");
    } catch (IOException | RuntimeException e) {
      LOG.warn("HL7 连接 {} 出错：{}", remote, e.getClass().getSimpleName());
      error = ErrorCode.IO_ERROR.toError(e.getClass().getSimpleName());
    } finally {
      close(socket);
      if (stopped() && !incomplete) {
        error = null; // 停止时由本机关闭连接，不算对方的问题
      }
      if (error != null) {
        failures.incrementAndGet();
      }
      connections.incrementAndGet();
      events.emit(KnifeEvent.of("hl7_connection", data("remote", remote, "messages", messages,
          "durationMs", (System.nanoTime() - start) / 1_000_000, "error", error == null ? null : describe(error))));
      open.remove(socket);
    }
  }

  private void receive(Socket socket, String remote, byte[] raw) {
    Hl7Message parsed = null;
    KnifeError error = null;
    try {
      parsed = Hl7Inspector.inspect(Hl7Files.split(raw).getFirst());
    } catch (KnifeException e) {
      error = e.toError();
    }
    Path path = null;
    try {
      path = save(raw, parsed == null ? null : parsed.controlId());
      saved.incrementAndGet();
    } catch (IOException | RuntimeException e) {
      LOG.warn("保存 HL7 消息失败：{}", e.getClass().getSimpleName());
      error = ErrorCode.IO_ERROR.toError("无法保存到 " + options.dir());
    }
    if (error != null) {
      failures.incrementAndGet();
    }
    AckMode mode = options.ack() == AckMode.NONE ? AckMode.NONE : path == null ? AckMode.AE
        : parsed == null ? AckMode.AR : options.ack();
    boolean sent = mode != AckMode.NONE && !pause(options.ackDelay().toMillis()) && reply(socket, raw, mode);

    Map<String, Object> d = data("remote", remote, "bytes", raw.length, "path", path == null ? null : path.toString(),
        "ackCode", mode == AckMode.NONE ? null : mode.name(), "ackSent", sent,
        "error", error == null ? null : describe(error));
    if (parsed != null) {
      put(d, "type", parsed.type());
      put(d, "controlId", parsed.controlId());
      put(d, "charsetVerdict", parsed.charset().verdict().name());
      put(d, "findings", parsed.findings().isEmpty() ? null : parsed.findings().stream().map(Finding::code).toList());
    }
    events.emit(KnifeEvent.of("hl7_received", d));
  }

  private boolean reply(Socket socket, byte[] raw, AckMode mode) {
    try {
      Mllp.write(socket.getOutputStream(), Hl7Ack.build(raw, mode.name(), options.aet()));
      return true;
    } catch (IOException e) {
      return false; // 对方没等应答就断开，随后的读取会结束这个连接
    }
  }

  private Path save(byte[] raw, String controlId) throws IOException {
    String id = controlId == null ? "" : controlId.replaceAll("[^A-Za-z0-9._-]", "-");
    if (id.isEmpty()) {
      id = "noid";
    }
    Path target = options.dir().resolve(TIME.format(LocalDateTime.now()) + "_"
        + id.substring(0, Math.min(id.length(), MAX_ID_LENGTH)) + "_" + sequence.incrementAndGet() + ".hl7");
    FileWriteSupport.writeAtomically(target, out -> out.write(raw));
    return target;
  }

  /** 等待这么久；期间被要求停止时立即返回 true。 */
  private boolean pause(long ms) {
    try {
      return stopping.await(ms, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return true;
    }
  }

  private static void await(BooleanSupplier done, long ms) {
    long deadline = System.nanoTime() + ms * 1_000_000;
    while (!done.getAsBoolean() && System.nanoTime() < deadline) {
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private static void close(AutoCloseable c) {
    if (c != null) {
      try {
        c.close();
      } catch (Exception e) {
        // 关闭失败时没有可做的
      }
    }
  }

  private static Map<String, Object> describe(KnifeError e) {
    return data("code", e.code(), "message", e.message());
  }

  /** 按键值对组成事件数据，略过值为 null 的项。 */
  private static Map<String, Object> data(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      put(m, (String) kv[i], kv[i + 1]);
    }
    return m;
  }

  private static void put(Map<String, Object> m, String key, Object value) {
    if (value != null) {
      m.put(key, value);
    }
  }
}
