package io.dcmknife.core.files;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 浏览运行后端那台机器的文件系统。每次最多返回 {@link #MAX_ENTRIES} 项，目录在前，名称不区分大小写排序。 */
public final class FileBrowser {
  public static final int MAX_ENTRIES = 2000;

  private final AppPaths paths;

  public FileBrowser(AppPaths paths) {
    this.paths = paths;
  }

  public List<Root> roots() {
    List<Root> roots = new ArrayList<>();
    roots.add(new Root("便携目录", paths.home().toAbsolutePath().toString()));
    roots.add(new Root("用户目录", Path.of(System.getProperty("user.home")).toAbsolutePath().toString()));
    for (Path root : FileSystems.getDefault().getRootDirectories()) {
      roots.add(new Root(root.toString(), root.toString()));
    }
    return roots;
  }

  public Listing list(String path) {
    Path dir = absolute(path).normalize();
    if (!Files.exists(dir)) {
      throw new KnifeException(ErrorCode.FILE_NOT_FOUND, path);
    }
    if (!Files.isDirectory(dir)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, path + " 不是目录");
    }
    record Named(Path path, String name, boolean directory) {}
    List<Named> all = new ArrayList<>();
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
      for (Path p : stream) {
        all.add(new Named(p, p.getFileName().toString(), Files.isDirectory(p)));
      }
    } catch (AccessDeniedException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "没有权限读取目录 " + dir, e);
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法读取目录 " + dir + "：" + e.getMessage(), e);
    }
    all.sort(Comparator.comparing((Named n) -> !n.directory())
        .thenComparing(Named::name, String.CASE_INSENSITIVE_ORDER));
    List<FileEntry> entries = new ArrayList<>(Math.min(all.size(), MAX_ENTRIES));
    for (Named n : all.subList(0, Math.min(all.size(), MAX_ENTRIES))) {
      try {
        var attrs = Files.readAttributes(n.path(), BasicFileAttributes.class);
        entries.add(new FileEntry(n.name(), n.path().toString(), n.directory(),
            n.directory() ? -1 : attrs.size(), attrs.lastModifiedTime().toInstant()));
      } catch (IOException e) {
        // 读不到属性的条目（无权限、已删除）直接跳过
      }
    }
    Path parent = dir.getParent();
    return new Listing(dir.toString(), parent == null ? null : parent.toString(), entries,
        all.size() > MAX_ENTRIES);
  }

  private static Path absolute(String path) {
    if (path == null || path.isBlank()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请使用绝对路径");
    }
    try {
      Path p = Path.of(path);
      if (!p.isAbsolute()) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请使用绝对路径：" + path);
      }
      return p;
    } catch (InvalidPathException e) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "路径不合法：" + path);
    }
  }
}
