package io.dcmknife.core.mwl;

import java.nio.file.Path;
import java.util.Set;

/**
 * MWL SCP 选项。
 *
 * @param bindHost 监听地址，null 时为 0.0.0.0
 * @param acceptCallingAets 允许的对方 AE，空集表示接受任意
 */
public record MwlScpOptions(String aet, String bindHost, int port, Path dataFile, Set<String> acceptCallingAets) {
  public MwlScpOptions {
    bindHost = bindHost == null ? "0.0.0.0" : bindHost;
    acceptCallingAets = acceptCallingAets == null ? Set.of() : Set.copyOf(acceptCallingAets);
  }
}
