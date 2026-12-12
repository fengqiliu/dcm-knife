package io.dcmknife.core.config;

public record Settings(String localAet, int storeScpPort, int mwlScpPort, int qrScpPort) {
  public static final Settings DEFAULTS = new Settings("DCMKNIFE", 11112, 11113, 11114);

  public Settings {
    Node.validateAet(localAet);
    Node.validatePort(storeScpPort);
    Node.validatePort(mwlScpPort);
    Node.validatePort(qrScpPort);
  }
}
