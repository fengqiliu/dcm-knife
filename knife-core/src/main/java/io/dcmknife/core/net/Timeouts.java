package io.dcmknife.core.net;

/**
 * 网络超时（毫秒）。
 *
 * @param connectMs 建立 TCP 连接
 * @param associateMs 发出关联请求后等待对方 A-ASSOCIATE-AC
 * @param responseMs 等待 DIMSE 响应
 * @param retrieveMs 等待 C-MOVE/C-GET 响应
 * @param releaseMs 等待释放响应
 */
public record Timeouts(int connectMs, int associateMs, int responseMs, int retrieveMs, int releaseMs) {

  public static Timeouts defaults() {
    return new Timeouts(5_000, 10_000, 30_000, 600_000, 5_000);
  }

  public Timeouts withConnectMs(int ms) {
    return new Timeouts(ms, associateMs, responseMs, retrieveMs, releaseMs);
  }

  public Timeouts withResponseMs(int ms) {
    return new Timeouts(connectMs, associateMs, ms, retrieveMs, releaseMs);
  }
}
