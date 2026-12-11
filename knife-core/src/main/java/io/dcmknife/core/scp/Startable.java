package io.dcmknife.core.scp;

/** 可以启动和停止的服务端（StorageScp、MwlScp）。 */
public interface Startable {
  void start();

  void stop();

  ScpSummary summary();
}
