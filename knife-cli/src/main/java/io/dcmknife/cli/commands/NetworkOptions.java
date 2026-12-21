package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeRef;
import io.dcmknife.core.config.NodeResolver;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.config.SettingsStore;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.result.WarningCodes;
import picocli.CommandLine.Option;

/** 网络命令共用的选项（picocli mixin）。 */
public class NetworkOptions {
  @Option(names = "--calling-ae", paramLabel = "<AE>", description = "本机 AE Title（默认取设置中的 localAet，初始为 DCMKNIFE）")
  String callingAe;

  @Option(names = "--connect-timeout", paramLabel = "<秒>", description = "建立连接的超时（默认 5 秒）")
  Integer connectTimeoutSeconds;

  @Option(names = "--response-timeout", paramLabel = "<秒>", description = "等待响应的超时（默认 30 秒）")
  Integer responseTimeoutSeconds;

  @Option(names = "--tls", description = "用 DICOM TLS 连接（节点已配置 TLS 时不必加）")
  boolean tls;

  @Option(names = "--tls-insecure", description = "用 TLS 连接但不校验对方证书，仅用于排查（隐含 --tls）")
  boolean tlsInsecure;

  public String callingAet(CommandContext ctx) {
    String aet = callingAe != null ? callingAe : new SettingsStore(ctx.paths()).load().localAet();
    if (aet.isBlank() || aet.length() > 16 || aet.contains("\\")) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--calling-ae 必须是 1–16 个字符，且不含反斜杠");
    }
    return aet;
  }

  public Timeouts timeouts() {
    return timeouts(connectTimeoutSeconds, responseTimeoutSeconds);
  }

  static Timeouts timeouts(Integer connectTimeoutSeconds, Integer responseTimeoutSeconds) {
    Timeouts t = Timeouts.defaults();
    if (connectTimeoutSeconds != null) {
      t = t.withConnectMs(seconds("--connect-timeout", connectTimeoutSeconds));
    }
    if (responseTimeoutSeconds != null) {
      t = t.withResponseMs(seconds("--response-timeout", responseTimeoutSeconds));
    }
    return t;
  }

  /** 按节点名或 {@code AE@主机:端口} 解析目标节点，并按 {@code --tls}、{@code --tls-insecure} 打开 TLS。 */
  public Node resolve(CommandContext ctx, String ref) {
    return withTls(ctx, new NodeResolver(new NodeStore(ctx.paths())).resolve(NodeRef.parse(ref)));
  }

  /** 按 {@code --tls}、{@code --tls-insecure} 打开节点的 TLS；跳过证书校验时给出警告。 */
  public Node withTls(CommandContext ctx, Node node) {
    Node n = tls || tlsInsecure ? node.withTls(tlsInsecure) : node;
    if (n.tls().insecure()) {
      ctx.addWarning(WarningCodes.TLS_INSECURE.toWarning(null));
    }
    return n;
  }

  public ScuConnector connector(CommandContext ctx) {
    return new ScuConnector(callingAet(ctx), timeouts(), ctx.verbose(), new DiagnosisStore(ctx.paths()));
  }

  private static int seconds(String option, int value) {
    if (value <= 0 || value > 86_400) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, option + " 必须在 1 到 86400 秒之间");
    }
    return value * 1000;
  }
}
