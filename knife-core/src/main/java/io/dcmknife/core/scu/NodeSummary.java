package io.dcmknife.core.scu;

import io.dcmknife.core.config.Node;

/** 任务记录和结果里使用的节点摘要。 */
public record NodeSummary(String name, String aet, String host, int port, boolean production) {
  public static NodeSummary of(Node n) {
    return new NodeSummary(n.name(), n.aet(), n.host(), n.port(), n.production());
  }

  public Node toNode() {
    return new Node(name, aet, host, port, production, null, null);
  }
}
