package io.dcmknife.cli.commands;

import java.awt.Desktop;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

final class BrowserLauncher {
  private BrowserLauncher() {}

  static boolean open(String url) {
    boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
    for (String browser : List.of("chrome", "msedge", "chromium")) {
      if (windows) {
        String relative = switch (browser) {
          case "chrome" -> "Google/Chrome/Application/chrome.exe";
          case "msedge" -> "Microsoft/Edge/Application/msedge.exe";
          default -> "Chromium/Application/chrome.exe";
        };
        for (String directory : List.of("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA")) {
          String base = System.getenv(directory);
          if (base != null) {
            Path exe = Path.of(base).resolve(relative);
            if (Files.isRegularFile(exe) && launch(exe.toString(), url)) {
              return true;
            }
          }
        }
        if (launch(browser + ".exe", url)) {
          return true;
        }
      } else if (launch(browser.equals("chrome") ? "google-chrome" : browser.equals("msedge")
          ? "microsoft-edge" : browser, url)) {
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
