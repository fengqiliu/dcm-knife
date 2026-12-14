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
    tls = tls == null ? TlsConfig.OFF : tls;
  }

  /**
   * DICOM TLS 设置。
   *
   * @param enabled 是否用 TLS 连接该节点
   * @param insecure 是否跳过证书校验（只用于排查，结果中会给出警告）
   */
  public record TlsConfig(boolean enabled, boolean insecure) {
    public static final TlsConfig OFF = new TlsConfig(false, false);

    public TlsConfig(boolean enabled) {
      this(enabled, false);
    }

    public TlsConfig {
      insecure = enabled && insecure;
    }
  }

  /** 同一节点，打开 TLS；{@code insecure} 为 true 时同时跳过证书校验。已打开的设置不会被关闭。 */
  public Node withTls(boolean insecure) {
    return new Node(name, aet, host, port, production, description,
        new TlsConfig(true, insecure || tls.enabled() && tls.insecure()));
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
