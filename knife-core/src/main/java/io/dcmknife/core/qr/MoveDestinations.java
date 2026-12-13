package io.dcmknife.core.qr;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.result.KnifeException;
import java.util.List;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.service.DicomServiceException;

/**
 * 把 C-MOVE 的目标 AE 解析为节点配置中的地址。每次解析重新读取节点表，运行期间新增的节点立即生效。
 * 拒绝生产节点（防止误发到生产 PACS）、地址与某个生产节点相同的节点（按主机和端口比较，不解析域名），以及同一 AE
 * 对应多个地址的情况，状态均为 0xA801。
 */
public final class MoveDestinations {
  private final NodeStore nodes;

  public MoveDestinations(NodeStore nodes) {
    this.nodes = nodes;
  }

  public Node resolve(String aet) throws DicomServiceException {
    String wanted = aet == null ? "" : aet.strip();
    List<Node> all;
    try {
      all = nodes.list();
    } catch (KnifeException e) {
      throw new DicomServiceException(Status.MoveDestinationUnknown, "无法读取节点配置：" + e.getMessage());
    }
    List<Node> matches = all.stream().filter(n -> n.aet().strip().equals(wanted)).toList();
    if (matches.isEmpty()) {
      throw new DicomServiceException(Status.MoveDestinationUnknown,
          "移动目标 AE " + wanted + " 不在节点配置中，请先在节点管理中添加该 AE 的地址和端口");
    }
    if (matches.stream().anyMatch(Node::production)) {
      throw new DicomServiceException(Status.MoveDestinationUnknown,
          "移动目标 AE " + wanted + " 是生产节点，模拟 QR 服务不会向生产节点发送影像");
    }
    if (matches.stream().map(n -> n.host() + ":" + n.port()).distinct().count() > 1) {
      throw new DicomServiceException(Status.MoveDestinationUnknown,
          "移动目标 AE " + wanted + " 在节点配置中对应多个地址，存在冲突，请只保留一个");
    }
    Node target = matches.getFirst();
    if (all.stream().anyMatch(n -> n.production() && sameAddress(n, target))) {
      throw new DicomServiceException(Status.MoveDestinationUnknown,
          "移动目标 AE " + wanted + " 的地址 " + target.host() + ":" + target.port()
              + " 与生产节点相同，模拟 QR 服务不会向生产节点发送影像");
    }
    return target;
  }

  private static boolean sameAddress(Node a, Node b) {
    return a.port() == b.port() && a.host().strip().equalsIgnoreCase(b.host().strip());
  }
}
