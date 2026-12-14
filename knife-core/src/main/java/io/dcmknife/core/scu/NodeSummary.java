package io.dcmknife.core.scu;

import io.dcmknife.core.config.Node;

/** 任务记录和结果里使用的节点摘要。 */
public record NodeSummary(String name, String aet, String host, int port, boolean production, Node.TlsConfig tls) {
  /** @param tls 未启用 TLS 时为 null，结果中省略 */
  public NodeSummary {
    tls = tls == null || !tls.enabled() ? null : tls;
  }

  public NodeSummary(String name, String aet, String host, int port, boolean production) {
    this(name, aet, host, port, production, null);
  }

  public static NodeSummary of(Node n) {
    return new NodeSummary(n.name(), n.aet(), n.host(), n.port(), n.production(), n.tls());
  }

  public Node toNode() {
    return new Node(name, aet, host, port, production, null, tls);
  }
}
