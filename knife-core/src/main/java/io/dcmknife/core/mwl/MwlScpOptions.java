package io.dcmknife.core.mwl;

import java.nio.file.Path;
import java.util.Set;

/**
 * MWL SCP 选项。
 *
 * @param bindHost 监听地址，null 时为 0.0.0.0
 * @param acceptCallingAets 允许的对方 AE，空集表示接受任意
 * @param mppsEnabled 是否同时接收 MPPS（N-CREATE/N-SET）
 * @param mppsDir MPPS 的保存目录；为 null 时不启用 MPPS
 */
public record MwlScpOptions(String aet, String bindHost, int port, Path dataFile, Set<String> acceptCallingAets,
    boolean mppsEnabled, Path mppsDir) {
  public MwlScpOptions {
    bindHost = bindHost == null ? "0.0.0.0" : bindHost;
    acceptCallingAets = acceptCallingAets == null ? Set.of() : Set.copyOf(acceptCallingAets);
  }

  /** 不带 MPPS 目录：MPPS 不启用。 */
  public MwlScpOptions(String aet, String bindHost, int port, Path dataFile, Set<String> acceptCallingAets) {
    this(aet, bindHost, port, dataFile, acceptCallingAets, true, null);
  }

  /** MPPS 实际是否启用：开关打开且给了目录。 */
  public boolean mpps() {
    return mppsEnabled && mppsDir != null;
  }
}
