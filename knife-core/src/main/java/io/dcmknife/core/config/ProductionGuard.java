package io.dcmknife.core.config;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 向生产节点发送前要求确认。目标本身是生产节点，或其主机和端口与某个生产节点相同（临时地址或未标记生产的别名），
 * 都按该生产节点处理，须提供 {@code --confirm-production <生产节点名>}。主机比较去空白、忽略大小写和末尾的点，
 * 不解析域名（与 QR 模拟服务的 C-MOVE 目标检查一致）。错误消息总以 {@code --confirm-production <节点名>} 结尾。
 */
public final class ProductionGuard {
  private ProductionGuard() {}

  public static void check(Node target, String confirmProduction) {
    check(target, List.of(), confirmProduction);
  }

  public static void check(Node target, List<Node> nodes, String confirmProduction) {
    Node production;
    String reason;
    if (target.production()) {
      production = target;
      reason = "";
    } else {
      Optional<Node> same = nodes.stream().filter(Node::production).filter(n -> sameAddress(n, target)).findFirst();
      if (same.isEmpty()) {
        return;
      }
      production = same.get();
      reason = "目标地址 " + target.host().strip() + ":" + target.port() + " 与生产节点 " + production.name()
          + " 相同，按生产节点处理；";
    }
    String confirmation = "--confirm-production " + production.name();
    if (confirmProduction == null) {
      throw new KnifeException(ErrorCode.CONFIRMATION_REQUIRED, reason + "请提供 " + confirmation);
    }
    if (!production.name().equals(confirmProduction)) {
      throw new KnifeException(ErrorCode.PRODUCTION_CONFIRMATION_MISMATCH, reason + "请使用 " + confirmation);
    }
  }

  private static boolean sameAddress(Node a, Node b) {
    return a.port() == b.port() && hostKey(a.host()).equals(hostKey(b.host()));
  }

  private static String hostKey(String host) {
    String h = host.strip();
    if (h.endsWith(".")) {
      h = h.substring(0, h.length() - 1);
    }
    return h.toLowerCase(Locale.ROOT);
  }
}
