package io.dcmknife.core.hl7;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class MllpTest {
  private static final Duration LIMIT = Duration.ofSeconds(5);
  private Socket peer;
  private Socket local;

  @BeforeEach
  void connect() throws IOException {
    try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      local = new Socket(server.getInetAddress(), server.getLocalPort());
      peer = server.accept();
    }
  }

  @AfterEach
  void close() throws IOException {
    peer.close();
    local.close();
  }

  private void send(String text) throws IOException {
    peer.getOutputStream().write(text.getBytes(UTF_8));
    peer.getOutputStream().flush();
  }

  private String read(Mllp.Reader reader) throws IOException {
    byte[] b = reader.read(LIMIT);
    return b == null ? null : new String(b, UTF_8);
  }

  @Test
  void writesOneFrame() throws IOException {
    var out = new ByteArrayOutputStream();
    Mllp.write(out, "MSH|\r".getBytes(UTF_8));
    assertThat(out.toString(UTF_8)).isEqualTo("\u000BMSH|\r\u001C\r");
  }

  @Test
  void returnsAtEndBlockWithoutTrailingCr() throws IOException {
    send("\u000BMSH|\r\u001C");
    long start = System.nanoTime();
    assertThat(read(new Mllp.Reader(local, 100))).isEqualTo("MSH|\r");
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
  }

  @Test
  void skipsNoiseBeforeStartBlockAndReadsFollowingFrames() throws IOException {
    send("\r\n\u000Bone\u001C\r\u000Btwo\u001C\r");
    var reader = new Mllp.Reader(local, 100);
    assertThat(read(reader)).isEqualTo("one");
    assertThat(read(reader)).isEqualTo("two");
  }

  @Test
  void readsFrameSplitAcrossWrites() throws Exception {
    var writer = Thread.ofVirtual().start(() -> {
      try {
        for (String part : new String[]{"\u000BMS", "H|张", "三\r", "\u001C", "\r"}) {
          send(part);
          Thread.sleep(20);
        }
      } catch (IOException | InterruptedException e) {
        throw new IllegalStateException(e);
      }
    });
    assertThat(read(new Mllp.Reader(local, 100))).isEqualTo("MSH|张三\r");
    writer.join();
  }

  /** 时限按整条消息算：对方不停地一个字节一个字节发，也会到时。 */
  @Test
  void limitCoversTheWholeMessage() {
    Thread.ofVirtual().start(() -> {
      try {
        send("\u000B");
        while (true) {
          send("x");
          Thread.sleep(50);
        }
      } catch (IOException | InterruptedException e) {
        // 测试结束时连接关闭
      }
    });
    long start = System.nanoTime();
    assertThatExceptionOfType(SocketTimeoutException.class)
        .isThrownBy(() -> new Mllp.Reader(local, 1000).read(Duration.ofMillis(300)));
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
  }

  @Test
  void distinguishesCloseBetweenAndInsideMessages() throws IOException {
    send("\u000Bone\u001C\r");
    var reader = new Mllp.Reader(local, 100);
    assertThat(read(reader)).isEqualTo("one");
    send("\u000Bhalf");
    peer.shutdownOutput();
    assertThatExceptionOfType(EOFException.class).isThrownBy(() -> reader.read(LIMIT));

    close();
    connect();
    peer.shutdownOutput();
    assertThat(read(new Mllp.Reader(local, 100))).isNull();
  }

  @Test
  void rejectsOversizedMessagesAndEndlessNoise() throws IOException {
    send("\u000B" + "x".repeat(101));
    assertThatExceptionOfType(Mllp.TooLargeException.class)
        .isThrownBy(() -> new Mllp.Reader(local, 100).read(LIMIT));
    close();
    connect();
    send("x".repeat(101));
    assertThatExceptionOfType(Mllp.TooLargeException.class)
        .isThrownBy(() -> new Mllp.Reader(local, 100).read(LIMIT));
  }
}
