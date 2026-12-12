package io.dcmknife.core.config;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.result.KnifeWarning;
import io.dcmknife.core.result.WarningCodes;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Optional;

public final class AppPaths {
  private final Path home;
  private final KnifeWarning fallbackWarning;

  private AppPaths(Path home, KnifeWarning fallbackWarning) {
    this.home = home;
    this.fallbackWarning = fallbackWarning;
  }

  public static AppPaths resolve(Path cliHome, String sysProp) {
    Path defaultHome = Path.of(System.getProperty("user.home"), ".dcmknife");
    String requested = cliHome != null ? cliHome.toString() : sysProp;
    if (requested == null || requested.isBlank()) {
      return defaultPaths(defaultHome, null);
    }
    try {
      Path home = cliHome != null ? cliHome : Path.of(requested);
      return new AppPaths(checkWritable(home), null);
    } catch (IOException | InvalidPathException | SecurityException e) {
      var warning = WarningCodes.HOME_FALLBACK.toWarning(requested + " → " + defaultHome);
      return defaultPaths(defaultHome, warning);
    }
  }

  private static AppPaths defaultPaths(Path home, KnifeWarning warning) {
    try {
      return new AppPaths(checkWritable(home), warning);
    } catch (IOException | SecurityException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法写入工作目录 " + home, e);
    }
  }

  private static Path checkWritable(Path home) throws IOException {
    Path directory = Files.createDirectories(home.toAbsolutePath().normalize());
    Files.delete(Files.createTempFile(directory, ".dcmknife-", ".tmp"));
    return directory;
  }

  public Path home() {
    return home;
  }

  public Path config() {
    return directory("config");
  }

  public Path data() {
    return directory("data");
  }

  public Path jobs() {
    return directory("data/jobs");
  }

  public Path received() {
    return directory("data/received");
  }

  public Path mwl() {
    return directory("data/mwl");
  }

  public Path anon() {
    return directory("data/anon");
  }

  public Path retrieved() {
    return directory("data/retrieved");
  }

  /** QR SCP 的索引库 {@code data/index.db}（不创建文件）。 */
  public Path indexDb() {
    return data().resolve("index.db");
  }

  public Path logs() {
    return directory("logs");
  }

  public Path diagnosis() {
    return directory("logs/diagnosis");
  }

  public Optional<KnifeWarning> fallbackWarning() {
    return Optional.ofNullable(fallbackWarning);
  }

  private Path directory(String relative) {
    Path directory = home.resolve(relative);
    try {
      return Files.createDirectories(directory);
    } catch (IOException | SecurityException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法创建目录 " + directory, e);
    }
  }
}
