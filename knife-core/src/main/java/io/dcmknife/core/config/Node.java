package io.dcmknife.core.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;

public record Node(String name, String aet, String host, int port,
                   @JsonProperty(required = true) boolean production,
                   String description, TlsConfig tls) {
  public Node {
    if (name != null || production) {
      validateName(name);
    }
    validateAet(aet);
    validateHost(host);
    validatePort(port);
    tls = tls == null ? new TlsConfig(false) : tls;
  }

  public record TlsConfig(boolean enabled) {
    public TlsConfig {
      if (enabled) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "当前版本不支持 TLS");
      }
    }
  }

  static void validateName(String name) {
    if (name == null || name.isBlank() || name.indexOf('@') >= 0
        || name.chars().anyMatch(Character::isISOControl)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "节点名不能为空或包含 @ 和控制字符");
    }
  }

  public static void validateAet(String aet) {
    if (aet == null || aet.isBlank() || aet.length() > 16 || aet.indexOf('\\') >= 0
        || aet.chars().anyMatch(Character::isISOControl)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "AE Title 须为 1–16 个字符，不能全为空格或包含反斜杠和控制字符");
    }
  }

  static void validateHost(String host) {
    if (host == null || host.isEmpty() || host.equals(".") || host.chars().anyMatch(
        c -> Character.isWhitespace(c) || Character.isISOControl(c) || "@:/\\".indexOf(c) >= 0)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "主机须使用主机名或 IPv4 地址");
    }
  }

  static void validatePort(int port) {
    if (port < 1 || port > 65535) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "端口须在 1–65535 范围内");
    }
  }
}
