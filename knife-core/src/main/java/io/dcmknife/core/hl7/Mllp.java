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

  /** 收到了内容，但其中没有消息开始符：对方没有按 MLLP 封包。 */
  static final class UnframedException extends IOException {
    private static final long serialVersionUID = 1L;

    UnframedException(int bytes) {
      super("收到 " + bytes + " 字节，但没有 MLLP 开始符 0x0B");
    }
  }

  /** 从一个连接上依次读取消息。 */
  static final class Reader {
    private final Socket socket;
    private final InputStream in;
    private final int maxBytes;
    private final byte[] buffer = new byte[8192];
    private int position;
    private int length;
    /** 正在读取的一条：是否已收到开始符，以及开始符之前空白以外的字节数。 */
    private boolean started;
    private int unframed;
    private Duration stallLimit;
    private Runnable onStall;

    Reader(Socket socket, int maxBytes) throws IOException {
      this.socket = socket;
      this.in = socket.getInputStream();
      this.maxBytes = maxBytes;
    }

    /** 不限时读取时，收到部分内容后这么久没有新的内容就调用一次 {@code action}（每条消息最多一次），然后继续等待。 */
    void onStall(Duration limit, Runnable action) {
      stallLimit = limit;
      onStall = action;
    }

    boolean started() {
      return started;
    }

    /**
     * 读取下一条消息。读到 {@code 0x1C} 就返回，不等后面的 CR：有的实现不发它。连接被重置与正常断开同样看待。
     *
     * @param limit 收完整条消息的总时限，null 表示不限
     * @return 对方在两条消息之间断开时为 null
     * @throws EOFException 消息没有发完就断开
     * @throws UnframedException 断开前收到了内容，但没有开始符
     * @throws SocketTimeoutException 到时仍没有收完
     */
    byte[] read(Duration limit) throws IOException {
      started = false;
      unframed = 0;
      long deadline = limit == null ? 0 : System.nanoTime() + limit.toNanos();
      boolean stalled = false;
      int skipped = 0;
      var message = new ByteArrayOutputStream();
      while (true) {
        if (position == length) {
          boolean watch = limit == null && onStall != null && !stalled && (started || unframed > 0);
          boolean more;
          try {
            more = fill(limit != null ? remaining(deadline) : watch ? millis(stallLimit.toNanos()) : 0);
          } catch (SocketTimeoutException e) {
            if (!watch) {
              throw e;
            }
            stalled = true;
            onStall.run();
            continue;
          } catch (SocketException e) {
            more = false;
          }
          if (!more) {
            if (started) {
              throw new EOFException("消息没有发完，连接已断开");
            }
            if (unframed > 0) {
              throw new UnframedException(unframed);
            }
            return null;
          }
          continue;
        }
        int b = buffer[position++] & 0xFF;
        if (started) {
          if (b == END_BLOCK) {
            return message.toByteArray();
          }
          if (message.size() >= maxBytes) {
            throw new TooLargeException(maxBytes);
          }
          message.write(b);
        } else if (b == START_BLOCK) {
          started = true;
        } else {
          unframed += b > ' ' ? 1 : 0;
          if (++skipped > maxBytes) {
            throw new TooLargeException(maxBytes);
          }
        }
      }
    }

    /**
     * 对方是否已经断开，最多等 {@code wait}。用在发送下一条之前：此时收到的内容只可能是前面消息的多余应答，直接丢弃，
     * 不能当成下一条的应答。
     */
    boolean closedByPeer(Duration wait) {
      long deadline = System.nanoTime() + wait.toNanos();
      try {
        do {
          // 至少读一次：等待时间很短时，也要能发现已经到达的断开
          if (!fill(Math.max(1, millis(deadline - System.nanoTime())))) {
            return true;
          }
        } while (System.nanoTime() < deadline);
        position = length;
        return false;
      } catch (SocketTimeoutException e) {
        return false;
      } catch (IOException e) {
        return true;
      }
    }

    private static int remaining(long deadline) throws SocketTimeoutException {
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        throw new SocketTimeoutException("没有在时限内收到完整的消息");
      }
      return millis(left);
    }

    /** 向上取整：soTimeout 为 0 表示不限时。 */
    private static int millis(long nanos) {
      return (int) Math.min(Math.max(0, (nanos + 999_999) / 1_000_000), Integer.MAX_VALUE);
    }

    /** 读入一批字节，返回 false 表示对方已断开。{@code timeoutMs} 为 0 时不限时。 */
    private boolean fill(int timeoutMs) throws IOException {
      position = 0;
      length = 0;
      socket.setSoTimeout(timeoutMs);
      int n = in.read(buffer);
      length = Math.max(n, 0);
      return n >= 0;
    }
  }
}
