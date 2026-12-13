package io.dcmknife.core.stgcmt;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeRef;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.result.KnifeException;
import java.util.Optional;

/**
 * 新开关联回报的目标：依次为 {@code --commit-reply-to}、节点表中 AE 等于请求方 Calling AE 的节点、请求方 IP 加
 * {@code --commit-reply-port}。
 */
public final class ReplyTargets {
  /** 解析结果：找到时 {@code node} 非空，否则 {@code diagnosis} 说明原因。 */
  public record Target(Node node, String diagnosis) {}

  private final String replyTo;
  private final Integer replyPort;
  private final NodeStore nodes;

  /** @param nodes 节点表，null 表示不查 */
  public ReplyTargets(String replyTo, Integer replyPort, NodeStore nodes) {
    this.replyTo = replyTo;
    this.replyPort = replyPort;
    this.nodes = nodes;
  }

  public Target resolve(String callingAet, String remoteHost) {
    if (replyTo != null) {
      try {
        NodeRef ref = NodeRef.parse(replyTo);
        if (ref.isAdHoc()) {
          return new Target(new Node(null, ref.aet(), ref.host(), ref.port(), false, null, null), null);
        }
        Optional<Node> named = nodes == null ? Optional.empty() : nodes.find(ref.name());
        return named.map(n -> new Target(n, null)).orElseGet(() -> new Target(null,
            "--commit-reply-to 指定的节点 " + ref.name() + " 不在节点表中；请先用 dcmknife node add 添加，"
                + "或改用 AE@主机:端口"));
      } catch (KnifeException e) {
        return new Target(null, "--commit-reply-to 无效：" + e.getMessage());
      }
    }
    if (nodes != null && callingAet != null) {
      try {
        Optional<Node> byAet = nodes.list().stream().filter(n -> callingAet.equals(n.aet())).findFirst();
        if (byAet.isPresent()) {
          return new Target(byAet.get(), null);
        }
      } catch (KnifeException e) {
        // 节点表读不出来时按没有处理，继续尝试 --commit-reply-port
      }
    }
    if (replyPort != null && remoteHost != null && callingAet != null) {
      try {
        return new Target(new Node(null, callingAet, remoteHost, replyPort, false, null, null), null);
      } catch (KnifeException e) {
        return new Target(null, "无法用请求方地址 " + remoteHost + ":" + replyPort + " 回报：" + e.getMessage());
      }
    }
    return new Target(null, "不知道把承诺结果发到哪里：请用 --commit-reply-to <节点名|AE@主机:端口> 指定，"
        + "或在节点表中添加 AE 为 " + callingAet + " 的节点，或用 --commit-reply-port 指定设备接收回报的端口");
  }
}
