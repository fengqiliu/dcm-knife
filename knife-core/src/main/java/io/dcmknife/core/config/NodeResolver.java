package io.dcmknife.core.config;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.Locale;

public final class NodeResolver {
  private final NodeStore store;

  public NodeResolver(NodeStore store) {
    this.store = store;
  }

  public Node resolve(NodeRef ref) {
    if (!ref.isAdHoc()) {
      return store.find(ref.name())
          .orElseThrow(() -> new KnifeException(ErrorCode.NODE_NOT_FOUND, ref.name()));
    }
    String host = hostKey(ref.host());
    return store.list().stream()
        .filter(Node::production)
        .filter(node -> node.port() == ref.port() && hostKey(node.host()).equals(host))
        .findFirst()
        .orElseGet(() -> new Node(null, ref.aet(), ref.host(), ref.port(), false, null, null));
  }

  private static String hostKey(String host) {
    if (host.endsWith(".")) {
      host = host.substring(0, host.length() - 1);
    }
    return host.toLowerCase(Locale.ROOT);
  }
}
