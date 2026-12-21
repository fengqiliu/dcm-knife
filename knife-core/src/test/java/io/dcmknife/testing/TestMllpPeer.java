package io.dcmknife.testing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** 按脚本应答的 MLLP 回环对端；封包处理独立于被测代码。 */
public final class TestMllpPeer implements AutoCloseable {
  /** 处理收到的第 {@code number} 条消息（跨连接累计，从 1 起）。 */
  @FunctionalInterface
  public interface Script {
    void reply(int number, String message, Socket socket) throws Exception;
  }

  private final ServerSocket server;
  private final Script script;
  private final List<byte[]> received = new CopyOnWriteArrayList<>();
  private final List<Socket> sockets = new CopyOnWriteArrayList<>();
  private final AtomicInteger number = new AtomicInteger();

  private TestMllpPeer(Script script) {
    this.script = script;
    try {
      server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    Thread.ofVirtual().start(this::accept);
  }

  public static TestMllpPeer start(Script script) {
    return new TestMllpPeer(script);
  }

  /** 依次用这些应答代码回复，用完后重复最后一个。 */
  public static TestMllpPeer acking(String... codes) {
    return start((n, message, socket) -> send(socket, ack(codes[Math.min(n, codes.length) - 1], controlId(message))));
  }

  public static String ack(String code, String controlId) {
    return "MSH|^~\\&|RIS|R1|HIS|H1|20261221100001||ACK|A1|P|2.4\rMSA|" + code + "|" + controlId + "\r";
  }

  public static String controlId(String message) {
    return message.split("\r")[0].split("\\|", -1)[9];
  }

  public static void send(Socket socket, String message) throws IOException {
    raw(socket, "\u000B" + message + "\u001C\r");
  }

  public static void raw(Socket socket, String text) throws IOException {
    OutputStream out = socket.getOutputStream();
    out.write(text.getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  public int port() {
    return server.getLocalPort();
  }

  public List<byte[]> received() {
    return received;
  }

  public int connections() {
    return sockets.size();
  }

  private void accept() {
    try {
      while (true) {
        Socket socket = server.accept();
        sockets.add(socket);
        Thread.ofVirtual().start(() -> serve(socket));
      }
    } catch (IOException e) {
      // 已关闭
    }
  }

  private void serve(Socket socket) {
    try {
      InputStream in = socket.getInputStream();
      var message = new ByteArrayOutputStream();
      for (int b = in.read(); b >= 0; b = in.read()) {
        if (b == 0x0B) {
          message.reset();
        } else if (b == 0x1C) {
          if (in.read() != '\r') {
            throw new IOException("0x1C 之后不是 CR");
          }
          received.add(message.toByteArray());
          script.reply(number.incrementAndGet(), message.toString(StandardCharsets.ISO_8859_1), socket);
        } else {
          message.write(b);
        }
      }
    } catch (Exception e) {
      // 连接已断开
    }
  }

  @Override
  public void close() {
    try {
      server.close();
      for (Socket s : sockets) {
        s.close();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
