package io.dcmknife.cli.commands;

import java.awt.Desktop;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

final class BrowserLauncher {
  private BrowserLauncher() {}

  static boolean open(String url) {
    for (String browser : candidates(System.getProperty("os.name"), System.getenv(),
        System.getProperty("user.home"), Files::isRegularFile)) {
      if (launch(browser, url)) {
        return true;
      }
    }
    try {
      if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
        Desktop.getDesktop().browse(URI.create(url));
        return true;
      }
    } catch (IOException | UnsupportedOperationException ignored) {
      // The caller prints the URL when there is no usable browser launcher.
    }
    return false;
  }

  /**
   * 可用 {@code --app} 打开的浏览器，按 Chrome、Edge、Chromium 的顺序。Windows 先找常见安装位置再找 PATH；macOS 只认
   * {@code /Applications} 和用户 {@code ~/Applications} 下已安装的应用包；其他系统按命令名在 PATH 中查找。
   */
  static List<String> candidates(String osName, Map<String, String> env, String userHome,
      Predicate<Path> installed) {
    String os = osName.toLowerCase(Locale.ROOT);
    var found = new ArrayList<String>();
    if (os.startsWith("windows")) {
      for (String[] browser : new String[][] {
          {"chrome", "Google/Chrome/Application/chrome.exe"},
          {"msedge", "Microsoft/Edge/Application/msedge.exe"},
          {"chromium", "Chromium/Application/chrome.exe"}}) {
        for (String directory : List.of("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA")) {
          String base = env.get(directory);
          if (base != null) {
            Path exe = Path.of(base).resolve(browser[1]);
            if (installed.test(exe)) {
              found.add(exe.toString());
            }
          }
        }
        found.add(browser[0] + ".exe");
      }
    } else if (os.startsWith("mac")) {
      for (String app : List.of("Google Chrome", "Microsoft Edge", "Chromium")) {
        for (String base : List.of("/Applications", userHome + "/Applications")) {
          Path exe = Path.of(base, app + ".app", "Contents", "MacOS", app);
          if (installed.test(exe)) {
            found.add(exe.toString());
            break;
          }
        }
      }
    } else {
      found.addAll(List.of("google-chrome", "microsoft-edge", "chromium"));
    }
    return found;
  }

  private static boolean launch(String executable, String url) {
    try {
      new ProcessBuilder(executable, "--app=" + url).redirectOutput(ProcessBuilder.Redirect.DISCARD)
          .redirectError(ProcessBuilder.Redirect.DISCARD).start();
      return true;
    } catch (IOException e) {
      return false;
    }
  }
}
