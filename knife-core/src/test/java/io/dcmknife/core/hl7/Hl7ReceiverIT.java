package io.dcmknife.core.hl7;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.hl7.Hl7ReceiverOptions.AckMode;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scp.ScpExitCondition;
import io.dcmknife.core.scp.ScpRunner;
import io.dcmknife.core.scp.ScpSummary;
import io.dcmknife.testing.TestHl7;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Timeout(30)
class Hl7ReceiverIT {
  private static final Timeouts QUICK = Timeouts.defaults().withResponseMs(5_000);
  @TempDir Path home;
  private final List<KnifeEvent> events = new CopyOnWriteArrayList<>();
  private Hl7Receiver receiver;

  private Path dir() {
    return home.resolve("hl7");
  }

  private Hl7Receiver start(AckMode ack, Duration delay) {
    receiver = new Hl7Receiver(new Hl7ReceiverOptions("DCMKNIFE", "127.0.0.1", 0, dir(), ack, delay), events::add);
    receiver.start();
    return receiver;
  }

  @AfterEach
  void stop() {
    if (receiver != null) {
      receiver.stop();
    }
    assertThat(events.toString()).doesNotContain("张三", TestHl7.PATIENT_ID);
  }

  private static byte[] order(String controlId) {
    return TestHl7.order(controlId, "UNICODE UTF-8", "张三").getBytes(UTF_8);
  }

  private static Hl7SendResult send(int port, Timeouts timeouts, byte[]... messages) {
    List<Hl7Sender.Outbound> out = new ArrayList<>();
    for (byte[] m : messages) {
      out.add(new Hl7Sender.Outbound("m.hl7", out.size() + 1, m));
    }
    return Hl7Sender.send(new Node(null, "HL7", "127.0.0.1", port, false, null, null), out, timeouts,
        EventSink.NOOP, StopSignal.NEVER);
  }

  private List<Path> saved() throws IOException {
    try (Stream<Path> files = Files.list(dir())) {
      return files.sorted().toList();
    }
  }

  private List<Map<String, Object>> data(String event) {
    return events.stream().filter(e -> e.event().equals(event)).map(KnifeEvent::data).toList();
  }

  private static void await(BooleanSupplier condition) {
    long deadline = System.nanoTime() + 5_000_000_000L;
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).as("等待超时").isLessThan(deadline);
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    }
  }

  private static byte[] exchange(Socket socket, String raw) throws IOException {
    socket.getOutputStream().write(raw.getBytes(UTF_8));
    socket.getOutputStream().flush();
    return new Mllp.Reader(socket, 10_000).read(Duration.ofSeconds(5));
  }

  @Test
  void savesTheExactBytesThenAccepts() throws Exception {
    var r = start(AckMode.AA, Duration.ZERO);
    assertThat(r.port()).isPositive();
    assertThat(data("scp_started")).singleElement().satisfies(d -> assertThat(d)
        .containsEntry("aet", "DCMKNIFE").containsEntry("host", "127.0.0.1").containsEntry("port", r.port())
        .containsEntry("dir", dir().toString()));
    byte[] gb = TestHl7.order("C1", "UNICODE UTF-8", "张三").getBytes(TestHl7.GB18030);
    var result = send(r.port(), QUICK, gb);
    assertThat(result.accepted()).as(result.toString()).isEqualTo(1);
    assertThat(saved()).singleElement().satisfies(f -> {
      assertThat(f.getFileName().toString()).matches("\\d{8}-\\d{6}-\\d{3}_C1_\\d+\\.hl7");
      assertThat(Files.readAllBytes(f)).isEqualTo(gb);
    });
    await(() -> data("hl7_connection").size() == 1);
    assertThat(data("hl7_received")).singleElement().satisfies(d -> assertThat(d)
        .containsEntry("type", "ORM^O01").containsEntry("controlId", "C1").containsEntry("ackCode", "AA")
        .containsEntry("ackSent", true).containsEntry("bytes", gb.length)
        .containsEntry("charsetVerdict", "MISMATCH_SUSPECTED").doesNotContainKey("error"));
    assertThat(data("hl7_connection").getFirst()).containsEntry("messages", 1).doesNotContainKey("error");
    assertThat(r.summary().filesStored()).isEqualTo(1);
    assertThat(r.summary().associations()).isEqualTo(1);
    assertThat(r.summary().failures()).isZero();
  }

  @Test
  void fileNameIsSafeForHostileControlId() throws Exception {
    var r = start(AckMode.AA, Duration.ZERO);
    assertThat(send(r.port(), QUICK, order("..\\..\\a/b:张" + "x".repeat(100))).accepted()).isEqualTo(1);
    assertThat(saved()).singleElement().satisfies(f -> {
      assertThat(f.getFileName().toString()).matches("[A-Za-z0-9._-]{1,80}");
      assertThat(f.getParent()).isEqualTo(dir());
    });
  }

  @Test
  void keepsRepeatedMessagesFromManyConnections() throws Exception {
    var r = start(AckMode.AA, Duration.ZERO);
    byte[][] batch = Stream.generate(() -> order("SAME")).limit(20).toArray(byte[][]::new);
    var senders = Stream.generate(() -> CompletableFuture.supplyAsync(() -> send(r.port(), QUICK, batch))).limit(5)
        .toList();
    for (var s : senders) {
      assertThat(s.join().accepted()).isEqualTo(20);
    }
    assertThat(saved()).hasSize(100);
    await(() -> data("hl7_connection").size() == 5);
    assertThat(r.summary().filesStored()).isEqualTo(100);
  }

  @ParameterizedTest
  @EnumSource(value = AckMode.class, names = {"AE", "AR"})
  void refusesOnRequestButStillSaves(AckMode mode) throws Exception {
    var result = send(start(mode, Duration.ZERO).port(), QUICK, order("C1"));
    assertThat(result.rejected()).isEqualTo(1);
    assertThat(result.items().getFirst().ack().code()).isEqualTo(mode.name());
    assertThat(saved()).hasSize(1);
    assertThat(receiver.summary().failures()).isZero();
  }

  @Test
  void canStaySilent() throws Exception {
    var result = send(start(AckMode.NONE, Duration.ZERO).port(), QUICK.withResponseMs(300), order("C1"));
    assertThat(result.error().orElseThrow().code()).isEqualTo(ErrorCode.HL7_ACK_TIMEOUT.name());
    assertThat(saved()).hasSize(1);
    assertThat(data("hl7_received")).singleElement()
        .satisfies(d -> assertThat(d).containsEntry("ackSent", false).doesNotContainKey("ackCode"));
  }

  @Test
  void delaysTheAck() {
    var result = send(start(AckMode.AA, Duration.ofSeconds(1)).port(), QUICK, order("C1"));
    assertThat(result.accepted()).isEqualTo(1);
    assertThat(result.items().getFirst().elapsedMs()).isGreaterThanOrEqualTo(950);
  }

  @Test
  void nonHl7ContentIsSavedAndRejected() throws Exception {
    var r = start(AckMode.AA, Duration.ZERO);
    try (var socket = new Socket("127.0.0.1", r.port())) {
      byte[] reply = exchange(socket, "\u000Bhello\u001C\r");
      assertThat(Hl7Inspector.inspect(reply).value("MSA-1")).contains("AR");
    }
    await(() -> !data("hl7_received").isEmpty());
    assertThat(data("hl7_received").getFirst().get("error").toString()).contains("NOT_HL7");
    assertThat(Files.readString(saved().getFirst())).isEqualTo("hello");
    assertThat(r.summary().failures()).isEqualTo(1);
  }

  @Test
  void saveFailureAnswersAe() throws Exception {
    var r = start(AckMode.AA, Duration.ZERO);
    Files.delete(dir());
    Files.writeString(dir(), "occupied");
    var result = send(r.port(), QUICK, order("C1"));
    assertThat(result.items().getFirst().ack().code()).isEqualTo("AE");
    await(() -> !data("hl7_received").isEmpty());
    assertThat(data("hl7_received").getFirst()).doesNotContainKey("path");
    assertThat(data("hl7_received").getFirst().get("error").toString()).contains("IO_ERROR");
    assertThat(r.summary().failures()).isEqualTo(1);
    assertThat(r.summary().filesStored()).isZero();
  }

  @Test
  void incompleteMessageFailsOnlyThatConnection() throws Exception {
    var r = start(AckMode.AA, Duration.ZERO);
    try (var stuck = new Socket("127.0.0.1", r.port()); var broken = new Socket("127.0.0.1", r.port())) {
      stuck.getOutputStream().write("\u000BMSH|half".getBytes(UTF_8));
      broken.getOutputStream().write("\u000BMSH|half".getBytes(UTF_8));
      broken.close();
      assertThat(send(r.port(), QUICK, order("C1")).accepted()).isEqualTo(1);
      await(() -> data("hl7_connection").size() == 2);
      assertThat(data("hl7_connection").stream().filter(d -> d.containsKey("error"))).singleElement()
          .satisfies(d -> assertThat(d.get("error").toString()).contains("PEER_CLOSED"));
      assertThat(r.summary().failures()).isEqualTo(1);
    }
  }

  @Test
  void oversizedMessageClosesTheConnection() throws Exception {
    var r = start(AckMode.AA, Duration.ZERO);
    try (var socket = new Socket("127.0.0.1", r.port())) {
      byte[] chunk = "x".repeat(1024 * 1024).getBytes(UTF_8);
      socket.getOutputStream().write(0x0B);
      for (int i = 0; i < 17; i++) {
        socket.getOutputStream().write(chunk);
      }
    } catch (IOException e) {
      // 接收端已断开
    }
    await(() -> !data("hl7_connection").isEmpty());
    assertThat(data("hl7_connection").getFirst().get("error").toString()).contains("INVALID_ARGUMENT");
    assertThat(saved()).isEmpty();
  }

  /** 端口探测和负载均衡健康检查只连接、不发消息。 */
  @Test
  void connectionWithoutMessagesIsNotAFailure() throws Exception {
    var r = start(AckMode.AA, Duration.ZERO);
    new Socket("127.0.0.1", r.port()).close();
    await(() -> !data("hl7_connection").isEmpty());
    assertThat(data("hl7_connection").getFirst()).containsEntry("messages", 0).doesNotContainKey("error");
    assertThat(r.summary().failures()).isZero();
  }

  @Test
  void maxFilesStopsAfterTheAck() {
    var condition = new ScpExitCondition(1, null, null, null);
    var sink = ScpRunner.counting(condition, events::add);
    var r = new Hl7Receiver(new Hl7ReceiverOptions("DCMKNIFE", "127.0.0.1", 0, dir(), AckMode.AA,
        Duration.ofMillis(300)), sink);
    var run = CompletableFuture.supplyAsync(() -> new ScpRunner().runUntil(List.of(r), condition, sink, List.of()));
    await(() -> !data("scp_started").isEmpty());
    assertThat(send(r.port(), QUICK, order("C1")).accepted()).isEqualTo(1);
    ScpSummary summary = run.join();
    assertThat(summary.exitReason()).isEqualTo(ScpExitCondition.MAX_FILES);
    assertThat(summary.filesStored()).isEqualTo(1);
    assertThat(summary.associations()).isEqualTo(1);
  }

  /** 应答延迟比空闲时限长时，要等应答发出后才开始计空闲。 */
  @Test
  void idleTimeoutWaitsForTheDelayedAck() {
    var condition = new ScpExitCondition(null, null, Duration.ofSeconds(1), null);
    var sink = ScpRunner.counting(condition, events::add);
    var r = new Hl7Receiver(new Hl7ReceiverOptions("DCMKNIFE", "127.0.0.1", 0, dir(), AckMode.AA,
        Duration.ofSeconds(2)), sink);
    var run = CompletableFuture.supplyAsync(() -> new ScpRunner().runUntil(List.of(r), condition, sink, List.of()));
    await(() -> !data("scp_started").isEmpty());
    var sent = send(r.port(), QUICK, order("C1"));
    assertThat(sent.accepted()).as(sent.toString()).isEqualTo(1);
    assertThat(run.join().exitReason()).isEqualTo(ScpExitCondition.IDLE_TIMEOUT);
  }

  @Test
  void connectionsCountTowardsTheAssociationLimit() {
    var condition = new ScpExitCondition(null, 1, null, null);
    ScpRunner.counting(condition, e -> { }).emit(KnifeEvent.of("hl7_connection", Map.of("messages", 0)));
    assertThat(condition.reached(java.time.Instant.now())).contains(ScpExitCondition.MAX_ASSOCIATIONS);
  }

  @Test
  void stopInterruptsTheAckDelay() {
    var r = start(AckMode.AA, Duration.ofSeconds(300));
    var sending = CompletableFuture.supplyAsync(() -> send(r.port(), QUICK.withResponseMs(20_000), order("C1")));
    await(() -> r.summary().filesStored() == 1);
    long start = System.nanoTime();
    r.stop();
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    assertThat(sending.join().accepted()).isZero();
    assertThat(data("hl7_received")).singleElement().satisfies(d -> assertThat(d).containsEntry("ackSent", false));
  }

  @Test
  void reportsAnOccupiedPort() {
    var r = start(AckMode.AA, Duration.ZERO);
    var second = new Hl7Receiver(new Hl7ReceiverOptions("X", "127.0.0.1", r.port(), dir(), AckMode.AA,
        Duration.ZERO), EventSink.NOOP);
    assertThatExceptionOfType(KnifeException.class).isThrownBy(second::start).extracting(KnifeException::code)
        .isEqualTo(ErrorCode.PORT_IN_USE);
  }

  @Test
  void validatesOptions() {
    assertThat(AckMode.parse("None")).isEqualTo(AckMode.NONE);
    assertThatExceptionOfType(KnifeException.class).isThrownBy(() -> AckMode.parse("xx"));
    assertThatExceptionOfType(KnifeException.class).isThrownBy(() -> new Hl7ReceiverOptions("X", "127.0.0.1", 0,
        dir(), AckMode.AA, Duration.ofSeconds(301)));
    assertThatExceptionOfType(KnifeException.class).isThrownBy(() -> new Hl7ReceiverOptions(" ", "127.0.0.1", 0,
        dir(), AckMode.AA, Duration.ZERO));
  }

  @Test
  void contentWithoutMllpFramingIsReported() throws Exception {
    var r = start(AckMode.AA, Duration.ZERO);
    try (var socket = new Socket("127.0.0.1", r.port())) {
      socket.getOutputStream().write(order("C1"));
    }
    await(() -> !data("hl7_connection").isEmpty());
    assertThat(data("hl7_connection").getFirst()).containsEntry("messages", 0);
    assertThat(data("hl7_connection").getFirst().get("error").toString()).contains("0x0B");
    assertThat(r.summary().failures()).isEqualTo(1);
  }

  /** 缺少结束符时对方通常保持连接等应答：运行中就要提醒，停止时也要计为失败。 */
  @Test
  void stalledMessageWarnsWhileOpenAndFailsAtStop() throws Exception {
    receiver = new Hl7Receiver(new Hl7ReceiverOptions("DCMKNIFE", "127.0.0.1", 0, dir(), AckMode.AA,
        Duration.ZERO), events::add, Duration.ofMillis(200));
    receiver.start();
    try (var stalled = new Socket("127.0.0.1", receiver.port()); var idle = new Socket("127.0.0.1", receiver.port())) {
      stalled.getOutputStream().write(0x0B);
      stalled.getOutputStream().write(order("C1"));
      await(() -> !data("warning").isEmpty());
      Thread.sleep(500);
      assertThat(data("warning")).singleElement().satisfies(d -> {
        assertThat(d).containsEntry("code", "HL7_INCOMPLETE_MESSAGE");
        assertThat(d.get("message").toString()).contains("0x1C", "127.0.0.1");
      });
      receiver.stop();
    }
    assertThat(receiver.summary().failures()).isEqualTo(1);
    assertThat(data("hl7_connection")).hasSize(2);
    assertThat(data("hl7_connection").stream().filter(d -> d.containsKey("error"))).hasSize(1);
  }
}
