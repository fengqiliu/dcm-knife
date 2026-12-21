package io.dcmknife.core.hl7;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.regex.Pattern;

/** HL7 发送目标：{@code 主机:端口}，或已保存的节点名（只用它的主机和端口）。 */
public final class Hl7Target {
  private static final Pattern ADDRESS = Pattern.compile("^([^:@]+):(\\d{1,5})$");

  private Hl7Target() {}

  public static Node resolve(String ref, NodeStore store) {
    if (ref == null || ref.isBlank() || ref.contains("@")) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "HL7 目标应为 主机:端口 或已保存的节点名，不带 AE Title");
    }
    var saved = store.list().stream().filter(n -> ref.equals(n.name())).findFirst();
    if (saved.isPresent()) {
      if (saved.get().tls().enabled()) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
            "节点 " + ref + " 启用了 TLS，HL7 发送不支持加密传输，未发送任何内容");
      }
      return saved.get();
    }
    var address = ADDRESS.matcher(ref);
    if (!address.matches()) {
      throw new KnifeException(ErrorCode.NODE_NOT_FOUND, ref);
    }
    return new Node(null, "HL7", address.group(1), Integer.parseInt(address.group(2)), false, null, null);
  }
}
