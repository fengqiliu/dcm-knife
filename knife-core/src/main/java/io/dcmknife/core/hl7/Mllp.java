package io.dcmknife.core.hl7;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.time.Duration;

/** MLLP 封包：{@code 0x0B} 消息 {@code 0x1C 0x0D}。 */
final class Mllp {
  private static final int START_BLOCK = 0x0B;
  private static final int END_BLOCK = 0x1C;

  private Mllp() {}

  /** 消息超过上限，或消息开始前的多余内容超过上限（对方很可能不是 HL7 接口）。 */
  static final class TooLargeException extends IOException {
    private static final long serialVersionUID = 1L;

    TooLargeException(int max) {
      super("超过 " + max + " 字节仍没有收到完整的消息");
    }
  }

  static void write(OutputStream out, byte[] message) throws IOException {
    byte[] frame = new byte[message.length + 3];
    frame[0] = START_BLOCK;
    System.arraycopy(message, 0, frame, 1, message.length);
    frame[frame.length - 2] = END_BLOCK;
    frame[frame.length - 1] = '\r';
    out.write(frame);
    out.flush();
  }

  /** 从一个连接上依次读取消息。 */
  static final class Reader {
    private final Socket socket;
    private final InputStream in;
    private final int maxBytes;
    private final byte[] buffer = new byte[8192];
    private int position;
    private int length;
    private boolean started;

    Reader(Socket socket, int maxBytes) throws IOException {
      this.socket = socket;
      this.in = socket.getInputStream();
      this.maxBytes = maxBytes;
    }

    /**
     * 读取下一条消息。读到 {@code 0x1C} 就返回，不等后面的 CR：有的实现不发它。
     *
     * @param limit 收完整条消息的总时限，null 表示不限
     * @return 对方在两条消息之间断开时为 null
     * @throws EOFException 消息没有发完就断开
     * @throws SocketTimeoutException 到时仍没有收完
     */
    byte[] read(Duration limit) throws IOException {
      try {
        return readFrame(limit);
      } catch (SocketException e) {
        // 连接被重置，与正常断开同样看待：要紧的是断在两条消息之间还是一条消息当中
        if (started) {
          throw new EOFException("消息没有发完，连接已断开");
        }
        return null;
      }
    }

    private byte[] readFrame(Duration limit) throws IOException {
      started = false;
      long deadline = limit == null ? 0 : System.nanoTime() + limit.toNanos();
      int skipped = 0;
      int b;
      while ((b = next(limit != null, deadline)) != START_BLOCK) {
        if (b < 0) {
          return null;
        }
        if (++skipped > maxBytes) {
          throw new TooLargeException(maxBytes);
        }
      }
      started = true;
      var message = new ByteArrayOutputStream();
      while ((b = next(limit != null, deadline)) != END_BLOCK) {
        if (b < 0) {
          throw new EOFException("消息没有发完，连接已断开");
        }
        if (message.size() >= maxBytes) {
          throw new TooLargeException(maxBytes);
        }
        message.write(b);
      }
      return message.toByteArray();
    }

    /** 对方是否已经断开；最多等 {@code wait}，期间收到的内容留给下一次 {@link #read}。 */
    boolean closedByPeer(Duration wait) {
      long deadline = System.nanoTime() + wait.toNanos();
      try {
        while (true) {
          // 只有封包末尾的 CR 时继续等：它总在断开之前到达
          while (position < length && buffer[position] == '\r') {
            position++;
          }
          if (position < length) {
            return false;
          }
          if (!fill(true, deadline)) {
            return true;
          }
        }
      } catch (SocketTimeoutException e) {
        return false;
      } catch (IOException e) {
        return true;
      }
    }

    private int next(boolean limited, long deadline) throws IOException {
      if (position == length && !fill(limited, deadline)) {
        return -1;
      }
      return buffer[position++] & 0xFF;
    }

    private boolean fill(boolean limited, long deadline) throws IOException {
      int timeout = 0;
      if (limited) {
        long left = (deadline - System.nanoTime()) / 1_000_000;
        if (left <= 0) {
          throw new SocketTimeoutException("没有在时限内收到完整的消息");
        }
        timeout = (int) Math.min(left, Integer.MAX_VALUE);
      }
      socket.setSoTimeout(timeout);
      int n = in.read(buffer);
      position = 0;
      length = Math.max(n, 0);
      return n >= 0;
    }
  }
}
