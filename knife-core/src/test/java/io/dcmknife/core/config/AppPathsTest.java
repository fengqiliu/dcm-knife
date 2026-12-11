package io.dcmknife.core.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class AppPathsTest {
  @Test
  void cliHomeWinsAndChildDirectoriesAreCreatedOnDemand(@TempDir Path temp) {
    Path home = temp.resolve("影像 数据");
    var paths = AppPaths.resolve(home, temp.resolve("launcher").toString());
    assertThat(paths.home()).isEqualTo(home);
    assertThat(paths.fallbackWarning()).isEmpty();
    assertThat(home.resolve("config")).doesNotExist();
    assertThat(paths.config()).isDirectory();
    assertThat(paths.jobs()).isDirectory().isEqualTo(home.resolve("data/jobs"));
    assertThat(paths.received()).isDirectory().isEqualTo(home.resolve("data/received"));
    assertThat(paths.mwl()).isDirectory().isEqualTo(home.resolve("data/mwl"));
    assertThat(paths.anon()).isDirectory().isEqualTo(home.resolve("data/anon"));
    assertThat(paths.retrieved()).isDirectory().isEqualTo(home.resolve("data/retrieved"));
    assertThat(paths.diagnosis()).isDirectory().isEqualTo(home.resolve("logs/diagnosis"));
  }

  @Test
  void usesLauncherHomeWhenNoCliHome(@TempDir Path temp) {
    assertThat(AppPaths.resolve(null, temp.toString()).home()).isEqualTo(temp);
  }

  @Test
  void fallsBackWhenTheRequestedHomeCannotBeWritten(@TempDir Path temp) throws Exception {
    Path file = Files.createFile(temp.resolve("文件"));
    String previous = System.setProperty("user.home", temp.toString());
    try {
      var paths = AppPaths.resolve(file, temp.resolve("launcher").toString());
      assertThat(paths.home()).isEqualTo(temp.resolve(".dcmknife"));
      assertThat(paths.fallbackWarning()).isPresent();
      assertThat(paths.fallbackWarning().orElseThrow().code()).isEqualTo("HOME_FALLBACK");
    } finally {
      System.setProperty("user.home", previous);
    }
  }
}
