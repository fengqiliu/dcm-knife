package io.dcmknife.core.scp;

import io.dcmknife.core.result.KnifeWarning;
import io.dcmknife.core.result.WarningCodes;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 检查 Windows 防火墙是否可能挡住入站连接。读注册表而不是 netsh：注册表的输出不随系统语言变化。
 *
 * <p>判断：任一配置文件（Domain、Standard、Public）开启了防火墙，且没有一条启用的入站 TCP 放行规则同时满足
 * "程序不限或就是当前 java" 和 "端口不限或包含当前端口"，就给出警告。
 */
public final class FirewallAdvisor {
  static final String POLICY =
      "HKLM\\SYSTEM\\CurrentControlSet\\Services\\SharedAccess\\Parameters\\FirewallPolicy";
  static final List<String> PROFILES = List.of("DomainProfile", "StandardProfile", "PublicProfile");
  private static final Pattern ENABLE = Pattern.compile("EnableFirewall\\s+REG_DWORD\\s+0x([0-9a-fA-F]+)");
  private static final Pattern RULE = Pattern.compile("REG_SZ\\s+(v\\d+\\.\\d+\\|.*)$");

  private FirewallAdvisor() {}

  /** 一条防火墙规则的字段；同名字段可能出现多次（如多个 LPort）。 */
  public record Rule(Map<String, List<String>> fields) {
    String first(String key) {
      List<String> v = fields.get(key);
      return v == null || v.isEmpty() ? null : v.getFirst();
    }

    List<String> all(String key) {
      return fields.getOrDefault(key, List.of());
    }
  }

  /** 只在 Windows 上检查；其他系统直接返回空。 */
  public static Optional<KnifeWarning> checkIfWindows(int port) {
    if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
      return Optional.empty();
    }
    String javaExe = ProcessHandle.current().info().command().orElse("");
    try {
      return check(javaExe, port, FirewallAdvisor::regQuery);
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /** @param regQuery 输入注册表键，返回 {@code reg query <键>} 的输出 */
  public static Optional<KnifeWarning> check(String javaExe, int port, Function<String, String> regQuery) {
    boolean enabled = PROFILES.stream()
        .anyMatch(p -> parseProfilesEnabled(regQuery.apply(POLICY + "\\" + p)));
    if (!enabled) {
      return Optional.empty();
    }
    List<Rule> rules = parseRules(regQuery.apply(POLICY + "\\FirewallRules"));
    if (rules.stream().anyMatch(r -> allows(r, javaExe, port))) {
      return Optional.empty();
    }
    String cmd = "netsh advfirewall firewall add rule name=\"dcmknife " + port
        + "\" dir=in action=allow protocol=TCP localport=" + port;
    return Optional.of(new KnifeWarning(WarningCodes.FIREWALL_MAY_BLOCK.name(),
        WarningCodes.FIREWALL_MAY_BLOCK.message() + "（端口 " + port + "）",
        "请管理员执行：" + cmd + "；或改用远程模式"));
  }

  public static boolean parseProfilesEnabled(String regOutput) {
    if (regOutput == null) {
      return false;
    }
    Matcher m = ENABLE.matcher(regOutput);
    while (m.find()) {
      if (Integer.parseInt(m.group(1), 16) != 0) {
        return true;
      }
    }
    return false;
  }

  public static List<Rule> parseRules(String regOutput) {
    List<Rule> rules = new ArrayList<>();
    if (regOutput == null) {
      return rules;
    }
    for (String line : regOutput.split("\\R")) {
      Matcher m = RULE.matcher(line.strip());
      if (!m.find()) {
        continue;
      }
      Map<String, List<String>> fields = new HashMap<>();
      for (String part : m.group(1).split("\\|")) {
        int eq = part.indexOf('=');
        if (eq > 0) {
          fields.computeIfAbsent(part.substring(0, eq), k -> new ArrayList<>()).add(part.substring(eq + 1));
        }
      }
      rules.add(new Rule(fields));
    }
    return rules;
  }

  static boolean allows(Rule r, String javaExe, int port) {
    if (!"TRUE".equalsIgnoreCase(r.first("Active")) || !"In".equalsIgnoreCase(r.first("Dir"))
        || !"Allow".equalsIgnoreCase(r.first("Action"))) {
      return false;
    }
    String protocol = r.first("Protocol");
    if (protocol != null && !protocol.equals("6")) {
      return false;
    }
    String app = r.first("App");
    if (app != null && !app.equalsIgnoreCase(javaExe)) {
      return false;
    }
    List<String> ports = r.all("LPort");
    return ports.isEmpty() || ports.stream().anyMatch(p -> portMatches(p, port));
  }

  private static boolean portMatches(String spec, int port) {
    for (String item : spec.split(",")) {
      String s = item.strip();
      try {
        int dash = s.indexOf('-');
        if (dash > 0) {
          int lo = Integer.parseInt(s.substring(0, dash).strip());
          int hi = Integer.parseInt(s.substring(dash + 1).strip());
          if (port >= lo && port <= hi) {
            return true;
          }
        } else if (Integer.parseInt(s) == port) {
          return true;
        }
      } catch (NumberFormatException e) {
        // 如 RPC、Ply2Disc 等关键字，不匹配具体端口
      }
    }
    return false;
  }

  private static String regQuery(String key) {
    try {
      Process p = new ProcessBuilder("reg", "query", key).redirectErrorStream(true).start();
      p.getOutputStream().close();
      byte[] out;
      try (InputStream in = p.getInputStream()) {
        out = in.readAllBytes();
      }
      if (!p.waitFor(5, TimeUnit.SECONDS)) {
        p.destroyForcibly();
      }
      return new String(out, Charset.defaultCharset());
    } catch (IOException e) {
      return "";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "";
    }
  }
}
