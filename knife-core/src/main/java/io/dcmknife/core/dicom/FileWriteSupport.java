package io.dcmknife.core.dicom;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** 安全写文件：先写同目录的 {@code .part} 临时文件，写完再替换目标，失败时不留半个文件。 */
public final class FileWriteSupport {

  /** 可以抛出 {@link IOException} 的写入回调。 */
  @FunctionalInterface
  public interface IOConsumer<T> {
    void accept(T t) throws IOException;
  }

  private FileWriteSupport() {}

  public static void writeAtomically(Path target, IOConsumer<OutputStream> writer) throws IOException {
    writeAtomically(target, writer, part -> {});
  }

  /** {@code beforeReplace} 在临时文件写完、替换目标之前以临时文件调用；抛异常时删除临时文件，目标不变。 */
  public static void writeAtomically(Path target, IOConsumer<OutputStream> writer, IOConsumer<Path> beforeReplace)
      throws IOException {
    Path absolute = target.toAbsolutePath();
    Path dir = absolute.getParent();
    if (dir != null) {
      Files.createDirectories(dir);
    }
    Path part = Files.createTempFile(dir, ".dcmknife-", ".part");
    try {
      try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(part))) {
        writer.accept(out);
      }
      beforeReplace.accept(part);
      try {
        Files.move(part, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(part, absolute, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(part);
    }
  }

  /** 备份路径：{@code x.bak}，已存在时依次尝试 {@code x.bak.1}、{@code x.bak.2}…… */
  public static Path backupPath(Path file) {
    Path candidate = file.resolveSibling(file.getFileName() + ".bak");
    for (int i = 1; Files.exists(candidate); i++) {
      candidate = file.resolveSibling(file.getFileName() + ".bak." + i);
    }
    return candidate;
  }
}
