package io.dcmknife.cli.commands;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BrowserLauncherTest {
  @Test
  void macOsUsesInstalledAppBundlesInPreferenceOrder() {
    Set<Path> installed = Set.of(
        Path.of("/Users/qa/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"),
        Path.of("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"),
        Path.of("/Applications/Chromium.app/Contents/MacOS/Chromium"));

    var found = BrowserLauncher.candidates("Mac OS X", Map.of(), "/Users/qa", installed::contains);

    // Path.toString() uses the separator of the machine running the test.
    assertThat(found).containsExactly(
        Path.of("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome").toString(),
        Path.of("/Users/qa/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge").toString(),
        Path.of("/Applications/Chromium.app/Contents/MacOS/Chromium").toString());
  }

  @Test
  void macOsWithoutChromiumBrowsersHasNoCandidates() {
    assertThat(BrowserLauncher.candidates("Mac OS X", Map.of(), "/Users/qa", p -> false)).isEmpty();
  }

  @Test
  void windowsPrefersInstalledExecutablesThenThePath() {
    var env = Map.of("ProgramFiles", "C:\\Program Files", "LOCALAPPDATA", "C:\\Users\\qa\\AppData\\Local");
    Path edge = Path.of("C:\\Program Files").resolve("Microsoft/Edge/Application/msedge.exe");

    var found = BrowserLauncher.candidates("Windows 11", env, "C:\\Users\\qa", edge::equals);

    assertThat(found).containsExactly("chrome.exe", edge.toString(), "msedge.exe", "chromium.exe");
  }

  @Test
  void linuxUsesCommandNames() {
    assertThat(BrowserLauncher.candidates("Linux", Map.of(), "/home/qa", p -> false))
        .containsExactly("google-chrome", "microsoft-edge", "chromium");
  }
}
