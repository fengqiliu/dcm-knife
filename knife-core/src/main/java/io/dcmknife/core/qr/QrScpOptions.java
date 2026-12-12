package io.dcmknife.core.qr;

import java.nio.file.Path;
import java.util.Set;

/**
 * QR SCP 选项。
 *
 * @param bindHost 监听地址，null 时为 0.0.0.0
 * @param dir 被索引并对外提供查询/获取的目录
 * @param acceptCallingAets 允许的对方 AE，空集表示接受任意
 */
public record QrScpOptions(String aet, String bindHost, int port, Path dir, Set<String> acceptCallingAets) {
  public QrScpOptions {
    bindHost = bindHost == null ? "0.0.0.0" : bindHost;
    acceptCallingAets = acceptCallingAets == null ? Set.of() : Set.copyOf(acceptCallingAets);
  }
}
