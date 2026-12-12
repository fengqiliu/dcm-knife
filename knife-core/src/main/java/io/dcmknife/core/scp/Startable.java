package io.dcmknife.core.scp;

/** 可以启动和停止的服务端（StorageScp、MwlScp）。 */
public interface Startable {
  void start();

  /** 请求中止正在进行的 {@link #start()}（例如 QR SCP 的首次索引）；默认什么也不做。 */
  default void cancelStart() {}

  void stop();

  ScpSummary summary();
}
