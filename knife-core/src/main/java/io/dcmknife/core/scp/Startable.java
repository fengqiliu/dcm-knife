package io.dcmknife.core.scp;

/** 可以启动和停止的服务端（各 SCP 和 HL7 接收端）。 */
public interface Startable {
  void start();

  /** 请求中止正在进行的 {@link #start()}（例如 QR SCP 的首次索引）；默认什么也不做。 */
  default void cancelStart() {}

  void stop();

  ScpSummary summary();

  /** 实际监听的端口；尚未监听时为 0。 */
  default int port() {
    return summary().port();
  }
}
