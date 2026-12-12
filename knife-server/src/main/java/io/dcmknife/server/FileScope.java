package io.dcmknife.server;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.files.FileBrowser;
import io.dcmknife.core.files.Listing;
import io.dcmknife.core.files.Root;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.javalin.http.ForbiddenResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;

/** 远程操作只使用管理员指定的共享目录，逐级拒绝符号链接及 Windows 联接。 */
final class FileScope {
  private final Path root;
  private final FileBrowser browser;

  FileScope(AppPaths paths, boolean remote, Path requested) {
    browser = new FileBrowser(paths);
    if (!remote && requested != null) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--root 仅用于远程模式");
    }
    try {
      root = remote ? Files.createDirectories(requested == null ? paths.data().resolve("remote") : requested)
          .toRealPath() : null;
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法创建远程共享目录", e);
    }
  }

  List<Root> roots() {
    return root == null ? browser.roots() : List.of(new Root("服务器共享目录", root.toString()));
  }

  Path defaultPath(Path local, String relative) {
    return root == null ? local : root.resolve(relative);
  }

  Listing list(String value) {
    Path dir = path(value);
    var listing = browser.list(dir.toString());
    return dir.equals(root) ? new Listing(listing.path(), null, listing.entries(), listing.truncated()) : listing;
  }

  Path path(String value) {
    Path target = FileApi.absolute(value);
    if (root == null) return target;
    if (!target.startsWith(root)) throw denied();
    try {
      Path current = root;
      check(current);
      for (Path part : root.relativize(target)) {
        current = current.resolve(part);
        if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) break;
        check(current);
      }
      return target;
    } catch (IOException e) {
      throw denied();
    }
  }

  Path tree(String value) {
    Path target = path(value);
    if (root != null && Files.isDirectory(target)) {
      try (var files = Files.walk(target)) {
        var iterator = files.iterator();
        while (iterator.hasNext()) {
          check(iterator.next());
        }
      } catch (IOException | UncheckedIOException e) {
        throw denied();
      }
    }
    return target;
  }

  private static void check(Path path) throws IOException {
    var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (attrs.isSymbolicLink() || attrs.isOther()) throw denied();
  }

  private static ForbiddenResponse denied() {
    return new ForbiddenResponse("请使用共享目录内的普通文件或目录，不支持链接");
  }
}
