package io.dcmknife.core.hl7;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

/**
 * HL7 模拟接收端的设置。
 *
 * @param aet 本机应用名：来信没写接收应用时用于应答，也显示在启动事件和汇总中
 * @param port 监听端口，0 由系统分配
 * @param dir 消息的保存目录
 * @param ackDelay 保存后等待多久再应答
 */
public record Hl7ReceiverOptions(String aet, String bindHost, int port, Path dir, AckMode ack, Duration ackDelay) {
  public static final int DEFAULT_PORT = 2575;
  public static final int MAX_DELAY_SECONDS = 300;

  /** 应答方式：接受、处理出错、拒收、不应答。 */
  public enum AckMode {
    AA, AE, AR, NONE;

    public static AckMode parse(String value) {
      for (AckMode mode : values()) {
        if (value != null && mode.name().equals(value.strip().toUpperCase(Locale.ROOT))) {
          return mode;
        }
      }
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "应答方式只能是 aa、ae、ar 或 none，当前为 '" + value + "'");
    }
  }

  public Hl7ReceiverOptions {
    Node.validateAet(aet);
    if (ackDelay.isNegative() || ackDelay.compareTo(Duration.ofSeconds(MAX_DELAY_SECONDS)) > 0) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "应答延迟须在 0 到 " + MAX_DELAY_SECONDS + " 秒之间");
    }
  }
}
