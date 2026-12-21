package io.dcmknife.core.hl7;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.hl7.Hl7SendResult.Item;
import io.dcmknife.core.hl7.Hl7SendResult.Outcome;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestHl7;
import io.dcmknife.testing.TestMllpPeer;
import io.dcmknife.testing.TestScp;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class Hl7SenderIT {
  private static final Timeouts QUICK = Timeouts.defaults().withConnectMs(2_000).withResponseMs(5_000);
  @TempDir Path dir;

  private static Node node(int port) {
    return new Node(null, "HL7", "127.0.0.1", port, false, null, null);
  }

  private static List<Hl7Sender.Outbound> orders(String... controlIds) {
    List<Hl7Sender.Outbound> out = new ArrayList<>();
    for (String id : controlIds) {
      out.add(new Hl7Sender.Outbound(id + ".hl7", 1, TestHl7.order(id, "UNICODE UTF-8", "张三").getBytes(UTF_8)));
    }
    return out;
  }

  private static Hl7SendResult send(int port, String... controlIds) {
    return send(port, QUICK, orders(controlIds));
  }

  private static Hl7SendResult send(int port, Timeouts timeouts, List<Hl7Sender.Outbound> messages) {
    var r = Hl7Sender.send(node(port), messages, timeouts, EventSink.NOOP, StopSignal.NEVER);
    assertThat(r.accepted() + r.rejected() + r.unknown() + r.notSent()).isEqualTo(r.total())
        .isEqualTo(messages.size()).isEqualTo(r.items().size());
    for (Item i : r.items()) {
      if (i.error() != null) {
        assertThat(i.error().toString()).doesNotContain("张三", TestHl7.PATIENT_ID);
      }
    }
    return r;
  }

  private static List<Outcome> outcomes(Hl7SendResult r) {
    return r.items().stream().map(Item::outcome).toList();
  }

  private static void assertError(Hl7SendResult r, ErrorCode code) {
    assertThat(r.error()).hasValueSatisfying(e -> assertThat(e.code()).isEqualTo(code.name()));
  }

  @Test
  void sendsEachMessageAfterThePreviousAckOnOneConnection() {
    List<KnifeEvent> events = new ArrayList<>();
    try (var peer = TestMllpPeer.acking("AA")) {
      var messages = orders("C1", "C2");
      var r = Hl7Sender.send(node(peer.port()), messages, QUICK, events::add, StopSignal.NEVER);
      assertThat(r.accepted()).isEqualTo(2);
      assertThat(r.error()).isEmpty();
      assertThat(r.target()).isEqualTo("127.0.0.1:" + peer.port());
      assertThat(peer.received()).containsExactly(messages.get(0).message(), messages.get(1).message());
      assertThat(peer.connections()).isEqualTo(1);
      assertThat(r.items()).extracting(Item::controlId).containsExactly("C1", "C2");
      assertThat(r.items().getFirst().type()).isEqualTo("ORM^O01");
      assertThat(r.items().getFirst().ack().code()).isEqualTo("AA");
      assertThat(r.items().getFirst().ack().message().value("MSA-2")).contains("C1");
    }
    assertThat(events).extracting(KnifeEvent::event).containsOnly("progress");
    assertThat(events.getLast().data()).containsEntry("done", 2).containsEntry("total", 2).containsEntry("failed", 0);
  }

  /** 不少接口每条应答后就断开：下一条还没有发出，重新连接不会造成重复。 */
  @Test
  void reconnectsWhenThePeerClosesAfterEachAck() {
    try (var peer = TestMllpPeer.start((n, message, socket) -> {
      TestMllpPeer.send(socket, TestMllpPeer.ack("AA", TestMllpPeer.controlId(message)));
      socket.close();
    })) {
      var r = send(peer.port(), "C1", "C2", "C3");
      assertThat(r.accepted()).as(r.toString()).isEqualTo(3);
      assertThat(peer.connections()).isEqualTo(3);
      assertThat(peer.received()).hasSize(3);
    }
  }

  @Test
  void continuesAfterRejection() {
    try (var peer = TestMllpPeer.acking("AE", "AA")) {
      var r = send(peer.port(), "C1", "C2");
      assertThat(outcomes(r)).containsExactly(Outcome.REJECTED, Outcome.ACCEPTED);
      assertThat(r.items().getFirst().ack().code()).isEqualTo("AE");
      assertThat(r.items().getFirst().ack().messageZh()).contains("处理出错");
      assertError(r, ErrorCode.HL7_REJECTED);
    }
  }

  @ParameterizedTest
  @CsvSource({"AA,ACCEPTED", "CA,ACCEPTED", "AE,REJECTED", "AR,REJECTED", "CE,REJECTED", "CR,REJECTED"})
  void mapsAckCodes(String code, Outcome outcome) {
    try (var peer = TestMllpPeer.acking(code)) {
      assertThat(outcomes(send(peer.port(), "C1"))).containsExactly(outcome);
    }
  }

  @Test
  void ackTimeoutIsUnknownAndStops() {
    try (var peer = TestMllpPeer.start((n, message, socket) -> { })) {
      var r = send(peer.port(), QUICK.withResponseMs(300), orders("C1", "C2"));
      assertThat(outcomes(r)).containsExactly(Outcome.UNKNOWN, Outcome.NOT_SENT);
      assertError(r, ErrorCode.HL7_ACK_TIMEOUT);
      assertThat(peer.received()).hasSize(1);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "MSH|^~\\&|RIS|R1|HIS|H1|2026||ACK|A1|P|2.4\rMSA|AA|OTHER\r",
      "MSH|^~\\&|RIS|R1|HIS|H1|2026||ACK|A1|P|2.4\rMSA|AA\r",
      "MSH|^~\\&|RIS|R1|HIS|H1|2026||ACK|A1|P|2.4\rMSA|XX|C1\r",
      "MSH|^~\\&|RIS|R1|HIS|H1|2026||ACK|A1|P|2.4\r",
      "OK 张三 P1001"})
  void invalidAckIsUnknownAndStops(String ack) {
    try (var peer = TestMllpPeer.start((n, message, socket) -> TestMllpPeer.send(socket, ack))) {
      var r = send(peer.port(), "C1", "C2");
      assertThat(outcomes(r)).containsExactly(Outcome.UNKNOWN, Outcome.NOT_SENT);
      assertError(r, ErrorCode.HL7_INVALID_ACK);
      assertThat(peer.received()).hasSize(1);
    }
  }

  @Test
  void peerClosesBeforeAck() {
    try (var peer = TestMllpPeer.start((n, message, socket) -> socket.close())) {
      var r = send(peer.port(), "C1", "C2");
      assertThat(outcomes(r)).containsExactly(Outcome.UNKNOWN, Outcome.NOT_SENT);
      assertError(r, ErrorCode.PEER_CLOSED);
      assertThat(r.error().orElseThrow().hint()).contains("HL7").doesNotContain("AE Title", "PACS");
    }
  }

  @Test
  void connectionRefusedSendsNothing() {
    var r = send(TestScp.freePort(), "C1", "C2");
    assertThat(outcomes(r)).containsExactly(Outcome.NOT_SENT, Outcome.NOT_SENT);
    assertError(r, ErrorCode.CONNECTION_REFUSED);
    assertThat(r.error().orElseThrow().hint()).contains("HL7").doesNotContain("AE Title", "PACS");
  }

  @Test
  void messageWithoutControlIdIsStillSent() {
    try (var peer = TestMllpPeer.start((n, message, socket) ->
        TestMllpPeer.send(socket, TestMllpPeer.ack("AA", "whatever")))) {
      var r = send(peer.port(), "");
      assertThat(outcomes(r)).containsExactly(Outcome.ACCEPTED);
      assertThat(r.items().getFirst().controlId()).isNull();
    }
  }

  @Test
  void stopWhileWaitingKeepsTheOutcomeUnknown() throws Exception {
    var arrived = new CountDownLatch(1);
    var stop = new StopSignal();
    try (var peer = TestMllpPeer.start((n, message, socket) -> arrived.countDown())) {
      Thread.ofVirtual().start(() -> {
        try {
          arrived.await();
        } catch (InterruptedException e) {
          return;
        }
        stop.stop();
      });
      long start = System.nanoTime();
      var r = Hl7Sender.send(node(peer.port()), orders("C1", "C2"), QUICK, EventSink.NOOP, stop);
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
      assertThat(outcomes(r)).containsExactly(Outcome.UNKNOWN, Outcome.NOT_SENT);
      assertError(r, ErrorCode.STOPPED);
      // STOPPED 的默认提示是“重新运行”，对已发出的消息会造成重复登记
      assertThat(r.error().orElseThrow().hint()).contains("不要直接重发").doesNotContain("重新运行");
    }
  }

  @Test
  void stoppedBeforeStartSendsNothing() {
    var stop = new StopSignal();
    stop.stop();
    try (var peer = TestMllpPeer.acking("AA")) {
      var r = Hl7Sender.send(node(peer.port()), orders("C1"), QUICK, EventSink.NOOP, stop);
      assertThat(outcomes(r)).containsExactly(Outcome.NOT_SENT);
      assertError(r, ErrorCode.STOPPED);
      assertThat(peer.received()).isEmpty();
    }
  }

  /** 对方建立连接后不读数据：大消息的写入会一直阻塞，同样按应答时限结束。 */
  @Test
  void peerThatNeverReadsDoesNotBlockForever() throws Exception {
    try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      server.setReceiveBufferSize(4096);
      String big = TestHl7.order("C1", "", "A") + "OBX|1|TX|||" + "x".repeat(12 * 1024 * 1024) + "\r";
      var r = send(server.getLocalPort(), QUICK.withResponseMs(500),
          List.of(new Hl7Sender.Outbound("big.hl7", 1, big.getBytes(UTF_8))));
      assertThat(outcomes(r)).containsExactly(Outcome.UNKNOWN);
      assertError(r, ErrorCode.HL7_ACK_TIMEOUT);
    }
  }

  @Test
  void loadNumbersMessagesAndRejectsAnyBadFile() throws Exception {
    Path two = Files.writeString(dir.resolve("two.hl7"),
        TestHl7.order("C1", "", "A") + TestHl7.order("C2", "", "B"));
    Path one = Files.writeString(dir.resolve("one.hl7"), TestHl7.order("C3", "", "C"));
    var loaded = Hl7Sender.load(List.of(two, one));
    assertThat(loaded).extracting(Hl7Sender.Outbound::index).containsExactly(1, 2, 1);
    assertThat(loaded).extracting(Hl7Sender.Outbound::path)
        .containsExactly(two.toString(), two.toString(), one.toString());
    Path bad = Files.writeString(dir.resolve("bad.txt"), "hello");
    assertThatExceptionOfType(KnifeException.class).isThrownBy(() -> Hl7Sender.load(List.of(one, bad)))
        .extracting(KnifeException::code).isEqualTo(ErrorCode.NOT_HL7);
  }

  /** 对方可能在任意一条应答后断开（按连接计数或空闲超时），不只是第一条之后。 */
  @Test
  void reconnectsWhenThePeerClosesLater() {
    try (var peer = TestMllpPeer.start((n, message, socket) -> {
      Thread.sleep(50);
      TestMllpPeer.send(socket, TestMllpPeer.ack("AA", TestMllpPeer.controlId(message)));
      if (n % 2 == 0) {
        socket.close();
      }
    })) {
      var r = send(peer.port(), "C1", "C2", "C3", "C4", "C5", "C6");
      assertThat(r.accepted()).as(r.toString()).isEqualTo(6);
      assertThat(peer.received()).hasSize(6);
    }
  }

  /** 增强应答模式的对方会在 CA 之后再发一次 AA 或 AE，不能当成下一条的应答。 */
  @Test
  void secondAckOfAnEarlierMessageIsNotTakenForTheNext() {
    try (var peer = TestMllpPeer.start((n, message, socket) -> {
      String id = TestMllpPeer.controlId(message);
      TestMllpPeer.send(socket, TestMllpPeer.ack(n == 1 ? "CA" : "AA", id));
      if (n == 1) {
        TestMllpPeer.send(socket, TestMllpPeer.ack("AE", id));
      }
    })) {
      assertThat(outcomes(send(peer.port(), "C1", "C2", ""))).containsOnly(Outcome.ACCEPTED);
    }
    try (var peer = TestMllpPeer.start((n, message, socket) -> {
      if (n == 1) {
        TestMllpPeer.send(socket, TestMllpPeer.ack("CA", "C1"));
      } else {
        TestMllpPeer.send(socket, TestMllpPeer.ack("AE", "C1")); // 迟到的第二次应答
        TestMllpPeer.send(socket, TestMllpPeer.ack("AA", TestMllpPeer.controlId(message)));
      }
    })) {
      assertThat(outcomes(send(peer.port(), "C1", "C2"))).containsOnly(Outcome.ACCEPTED);
    }
  }

  @Test
  void unknownOutcomeTakesPrecedenceOverRejection() {
    try (var peer = TestMllpPeer.start((n, message, socket) -> {
      if (n == 1) {
        TestMllpPeer.send(socket, TestMllpPeer.ack("AE", "C1"));
      }
    })) {
      var r = send(peer.port(), QUICK.withResponseMs(300), orders("C1", "C2"));
      assertThat(outcomes(r)).containsExactly(Outcome.REJECTED, Outcome.UNKNOWN);
      assertError(r, ErrorCode.HL7_ACK_TIMEOUT);
    }
  }

  @Test
  void replyWithoutMllpFramingIsAnInvalidAck() {
    try (var peer = TestMllpPeer.start((n, message, socket) -> {
      TestMllpPeer.raw(socket, "HTTP/1.1 400 Bad Request\r\n\r\n");
      socket.close();
    })) {
      var r = send(peer.port(), "C1");
      assertThat(outcomes(r)).containsExactly(Outcome.UNKNOWN);
      assertError(r, ErrorCode.HL7_INVALID_ACK);
    }
  }
}
