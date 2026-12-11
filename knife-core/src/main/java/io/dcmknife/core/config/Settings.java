package io.dcmknife.core.config;

public record Settings(String localAet, int storeScpPort, int mwlScpPort) {
  public static final Settings DEFAULTS = new Settings("DCMKNIFE", 11112, 11113);

  public Settings {
    Node.validateAet(localAet);
    Node.validatePort(storeScpPort);
    Node.validatePort(mwlScpPort);
  }
}
