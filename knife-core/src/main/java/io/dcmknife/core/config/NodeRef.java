package io.dcmknife.core.config;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.regex.Pattern;

public record NodeRef(String name, String aet, String host, int port) {
  private static final Pattern AD_HOC = Pattern.compile("^([^@\\\\]{1,16})@([^:@]+):(\\d{1,5})$");

  public NodeRef {
    if (name == null) {
      Node.validateAet(aet);
      Node.validateHost(host);
      Node.validatePort(port);
    } else {
      Node.validateName(name);
    }
  }

  public static NodeRef parse(String value) {
    if (value == null || !value.contains("@")) {
      Node.validateName(value);
      return new NodeRef(value, null, null, 0);
    }
    var match = AD_HOC.matcher(value);
    if (!match.matches()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "临时地址须使用 AE@主机:端口 格式");
    }
    return new NodeRef(null, match.group(1), match.group(2), Integer.parseInt(match.group(3)));
  }

  public boolean isAdHoc() {
    return name == null;
  }
}
