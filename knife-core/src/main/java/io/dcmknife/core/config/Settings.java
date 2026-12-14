package io.dcmknife.core.config;

/**
 * 本机设置。{@code commitListenPort} 为存储承诺客户端接收 PACS 另开关联回报的端口，null 表示不监听。
 */
public record Settings(String localAet, int storeScpPort, int mwlScpPort, int qrScpPort, Integer commitListenPort) {
  public static final Settings DEFAULTS = new Settings("DCMKNIFE", 11112, 11113, 11114, null);

  public Settings(String localAet, int storeScpPort, int mwlScpPort, int qrScpPort) {
    this(localAet, storeScpPort, mwlScpPort, qrScpPort, null);
  }

  public Settings {
    Node.validateAet(localAet);
    Node.validatePort(storeScpPort);
    Node.validatePort(mwlScpPort);
    Node.validatePort(qrScpPort);
    if (commitListenPort != null && commitListenPort != 0) Node.validatePort(commitListenPort);
  }
}
