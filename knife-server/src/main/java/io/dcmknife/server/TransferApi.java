package io.dcmknife.server;

import io.dcmknife.core.dicom.DicomFiles;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class TransferApi {
  private static final long LIMIT = 512L * 1024 * 1024;
  private final FileScope scope;

  TransferApi(FileScope scope) {
    this.scope = scope;
  }

  void register(JavalinConfig cfg) {
    cfg.routes.post("/api/files/upload", this::upload);
    cfg.routes.post("/api/files/download", this::download);
  }

  private void upload(Context ctx) {
    Path dir = scope.path(ctx.queryParam("dir"));
    String name = ctx.queryParam("name");
    if (!Files.isDirectory(dir) || name == null || name.isBlank() || name.startsWith(".")
        || name.contains("/") || name.contains("\\") || name.contains(":") || name.chars().anyMatch(Character::isISOControl)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请指定有效的目录和单个文件名");
    }
    if (!name.toLowerCase(Locale.ROOT).endsWith(".dcm")) name += ".dcm";
    Path target = scope.path(dir + dir.getFileSystem().getSeparator() + name);
    if (ctx.req().getContentLengthLong() > LIMIT) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "单个文件不能超过 512 MiB");
    }
    try {
      Path temp = Files.createTempFile(dir, ".upload-", ".part");
      try {
        try (var input = ctx.req().getInputStream(); var output = Files.newOutputStream(temp)) {
          byte[] buffer = new byte[65536];
          long total = 0;
          for (int n; (n = input.read(buffer)) >= 0;) {
            total += n;
            if (total > LIMIT) {
              throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "单个文件不能超过 512 MiB");
            }
            output.write(buffer, 0, n);
          }
        }
        if (!DicomFiles.probe(temp).dicom()) {
          throw new KnifeException(ErrorCode.NOT_DICOM, "上传文件无法识别为 DICOM，请检查源文件");
        }
        Files.move(temp, target);
        ctx.status(201).json(Map.of("path", target.toString()));
      } finally {
        Files.deleteIfExists(temp);
      }
    } catch (FileAlreadyExistsException e) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "文件已存在，请重命名后重试");
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "上传失败，请检查目录权限和可用空间", e);
    }
  }

  private record Selection(List<String> paths) {}

  private void download(Context ctx) {
    var paths = UiServer.body(ctx, Selection.class).paths();
    if (paths == null || paths.isEmpty() || paths.size() > 200) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请选取 1–200 个文件");
    }
    List<Path> files = paths.stream().map(scope::path).toList();
    long total = 0;
    try {
      for (Path file : files) {
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "仅支持下载可读文件，请勿选择目录");
        }
        if (Files.size(file) > LIMIT - total) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "单次下载不能超过 512 MiB，请分批下载");
        }
        total += Files.size(file);
      }
      ctx.header("X-Content-Type-Options", "nosniff");
      if (files.size() == 1) {
        ctx.header("Content-Disposition", "attachment");
        ctx.contentType("application/octet-stream").result(Files.newInputStream(files.getFirst()));
        return;
      }
      ctx.header("Content-Disposition", "attachment; filename=files.zip");
      ctx.contentType("application/zip");
      try (var zip = new ZipOutputStream(ctx.outputStream())) {
        int index = 0;
        for (Path file : files) {
          String name = file.getFileName().toString().replace('\\', '_').replace(':', '_');
          zip.putNextEntry(new ZipEntry(++index + "-" + name));
          Files.copy(file, zip);
          zip.closeEntry();
        }
      }
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "下载失败，请检查文件是否仍然可读", e);
    }
  }
}
