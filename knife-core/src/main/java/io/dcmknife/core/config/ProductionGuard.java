package io.dcmknife.core.config;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 向生产节点发送前要求确认。目标本身是生产节点，或其主机和端口与某个生产节点相同（临时地址或未标记生产的别名），
 * 都按该生产节点处理，须提供 {@code --confirm-production <生产节点名>}。主机比较去空白、忽略大小写和末尾的点，
 * 数字 IPv4 的不同写法按同一地址处理，不解析域名（与 QR 模拟服务的 C-MOVE 目标检查一致）。错误消息总以 {@code --confirm-production <节点名>} 结尾。
 */
public final class ProductionGuard {
  private ProductionGuard() {}

  public static void check(Node target, String confirmProduction) {
    check(target, List.of(), confirmProduction);
  }

  /** 界面确认框与实际校验使用相同的节点匹配规则。 */
  public static Optional<Node> productionNode(Node target, List<Node> nodes) {
    return target.production() ? Optional.of(target)
        : nodes.stream().filter(Node::production).filter(n -> sameAddress(n, target)).findFirst();
  }

  public static void check(Node target, List<Node> nodes, String confirmProduction) {
    productionNode(target, nodes).ifPresent(production -> confirm(production, target.production() ? ""
        : "目标地址 " + target.host().strip() + ":" + target.port() + " 与生产节点 " + production.name()
            + " 相同，按生产节点处理；", confirmProduction));
  }

  /**
   * HL7 发送使用的匹配规则：只比较主机。同一台 RIS 或 PACS 的 HL7 端口与 DICOM 端口不同，按端口比较拦不住。
   * 主机相同的生产节点有多个时，优先取端口也相同的。
   */
  public static Optional<Node> productionHost(Node target, List<Node> nodes) {
    return productionNode(target, nodes).or(() -> nodes.stream().filter(Node::production)
        .filter(n -> hostKey(n.host()).equals(hostKey(target.host()))).findFirst());
  }

  /** 按 {@link #productionHost} 的规则要求确认。 */
  public static void checkHost(Node target, List<Node> nodes, String confirmProduction) {
    productionHost(target, nodes).ifPresent(production -> confirm(production, target.production() ? ""
        : "目标主机 " + target.host().strip() + " 与生产节点 " + production.name() + " 相同，按生产节点处理；",
        confirmProduction));
  }

  private static void confirm(Node production, String reason, String confirmProduction) {
    String confirmation = "--confirm-production " + production.name();
    if (confirmProduction == null) {
      throw new KnifeException(ErrorCode.CONFIRMATION_REQUIRED, reason + "请提供 " + confirmation);
    }
    if (!production.name().equals(confirmProduction)) {
      throw new KnifeException(ErrorCode.PRODUCTION_CONFIRMATION_MISMATCH, reason + "请使用 " + confirmation);
    }
  }

  /**
   * 主机和端口是否相同。主机比较去空白、忽略大小写和末尾的点；纯数字的 IPv4 写法（Java 接受的 1 至 4 段十进制，
   * 如 {@code 127.1}、{@code 127.000.000.001}、{@code 2130706433}）先规范为点分四段再比较。不解析域名，
   * 所以 {@code localhost} 与 {@code 127.0.0.1} 不算相同。
   */
  public static boolean sameAddress(Node a, Node b) {
    return a.port() == b.port() && hostKey(a.host()).equals(hostKey(b.host()));
  }

  private static String hostKey(String host) {
    String h = host.strip();
    if (h.endsWith(".")) {
      h = h.substring(0, h.length() - 1);
    }
    String ipv4 = canonicalIpv4(h);
    return ipv4 != null ? ipv4 : h.toLowerCase(Locale.ROOT);
  }

  /** 按 InetAddress 的十进制规则把 1 至 4 段数字写法转成点分四段；不是这种写法或越界时返回 null。 */
  private static String canonicalIpv4(String h) {
    if (!h.matches("[0-9]+(\\.[0-9]+){0,3}")) {
      return null;
    }
    String[] parts = h.split("\\.");
    long value = 0;
    for (int i = 0; i < parts.length; i++) {
      if (parts[i].length() > 10) {
        return null;
      }
      long part = Long.parseLong(parts[i]);
      boolean last = i == parts.length - 1;
      long max = last ? (1L << (8 * (4 - i))) - 1 : 255;
      if (part > max) {
        return null;
      }
      value = last ? (value << (8 * (4 - i))) | part : (value << 8) | part;
    }
    return ((value >> 24) & 0xff) + "." + ((value >> 16) & 0xff) + "." + ((value >> 8) & 0xff) + "." + (value & 0xff);
  }
}
