package io.dcmknife.server;

import io.dcmknife.core.charset.CharsetCandidates;
import io.dcmknife.core.charset.CharsetFixer;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.dicom.BatchRewriter;
import io.dcmknife.core.dicom.FileWriteSupport;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.dump.DumpOptions;
import io.dcmknife.core.dump.DumpService;
import io.dcmknife.core.edit.EditRequest;
import io.dcmknife.core.edit.EditService;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.files.FileBrowser;
import io.dcmknife.core.image.ThumbnailService;
import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** 文件检查页的接口：浏览、检查、缩略图、修改 tag、修复字符集。修改类操作一次只处理一个文件。 */
final class FileApi {
  private static final String FILES = "/api/files";

  private final FileBrowser browser;
  private final DumpService dump = new DumpService();
  private final ThumbnailService thumbnails = new ThumbnailService();
  private final EditService edits = new EditService();

  FileApi(AppPaths paths) {
    this.browser = new FileBrowser(paths);
  }

  /** 修改结果；{@code backup} 只在原地修改时非空。 */
  record RewriteResult(String input, String output, String backup) {}

  record EditBody(String path, Map<String, String> sets, List<String> deletes, String outputDir, boolean inPlace) {}

  record CharsetFixBody(String path, String from, String to, String outputDir, boolean inPlace) {}

  void register(JavalinConfig cfg) {
    cfg.routes.get(FILES + "/roots", ctx -> ctx.json(browser.roots()));
    cfg.routes.get(FILES, ctx -> ctx.json(browser.list(ctx.queryParam("path"))));
    cfg.routes.get(FILES + "/inspect", ctx -> ctx.json(dump.dump(file(ctx.queryParam("path")), new DumpOptions(0, true))));
    cfg.routes.get(FILES + "/thumbnail", ctx -> {
      String size = ctx.queryParam("size");
      byte[] png = thumbnails.png(file(ctx.queryParam("path")), size == null ? ThumbnailService.DEFAULT_SIZE : size(size));
      ctx.contentType("image/png").result(png);
    });
    cfg.routes.post(FILES + "/edit", ctx -> {
      EditBody body = UiServer.body(ctx, EditBody.class);
      Path input = file(body.path());
      Map<TagPath, String> sets = new LinkedHashMap<>();
      if (body.sets() != null) {
        body.sets().forEach((k, v) -> sets.put(TagPath.parse(k), v));
      }
      List<TagPath> deletes = new ArrayList<>();
      if (body.deletes() != null) {
        body.deletes().forEach(d -> deletes.add(TagPath.parse(d)));
      }
      Path outputDir = outputDir(body.outputDir(), body.inPlace());
      rewrite(ctx, input, body.inPlace(), events -> edits.run(
          new EditRequest(List.of(input), sets, deletes, outputDir, body.inPlace()), events));
    });
    cfg.routes.post(FILES + "/charset-fix", ctx -> {
      CharsetFixBody body = UiServer.body(ctx, CharsetFixBody.class);
      Path input = file(body.path());
      String source = CharsetCandidates.normalize(required(body.from(), "源编码"));
      String target = CharsetCandidates.normalize(required(body.to(), "目标编码"));
      CharsetFixer.checkCodes(source, target);
      var rewriteTarget = new BatchRewriter.Target(List.of(input), outputDir(body.outputDir(), body.inPlace()),
          body.inPlace());
      rewrite(ctx, input, body.inPlace(),
          events -> BatchRewriter.run(rewriteTarget, ds -> CharsetFixer.fix(ds, source, target), events));
    });
  }

  private interface Rewrite {
    BatchSummary run(EventSink events);
  }

  private static void rewrite(Context ctx, Path input, boolean inPlace, Rewrite rewrite) {
    String backup = inPlace ? FileWriteSupport.backupPath(input).toString() : null;
    var output = new AtomicReference<String>();
    BatchSummary summary = rewrite.run(e -> {
      if ("file_done".equals(e.event())) {
        output.set(String.valueOf(e.data().get("output")));
      }
    });
    if (!summary.failures().isEmpty() || output.get() == null) {
      BatchSummary.FileFailure f = summary.failures().isEmpty()
          ? new BatchSummary.FileFailure(input.toString(), ErrorCode.INTERNAL_ERROR.name(), "没有写出文件")
          : summary.failures().getFirst();
      ErrorCode code = ErrorCode.valueOf(f.code());
      ctx.status(UiServer.statusOf(code)).json(new KnifeError(f.code(), f.message(), code.hint()));
      return;
    }
    ctx.json(new RewriteResult(input.toString(), output.get(), backup));
  }

  private static Path file(String path) {
    Path p = absolute(path);
    if (!Files.exists(p)) {
      throw new KnifeException(ErrorCode.FILE_NOT_FOUND, path);
    }
    if (!Files.isRegularFile(p)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, path + " 不是文件");
    }
    return p;
  }

  private static Path outputDir(String outputDir, boolean inPlace) {
    if (inPlace) {
      return null;
    }
    if (outputDir == null || outputDir.isBlank()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请填写输出目录，或选择原地修改（会保留 .bak 备份）");
    }
    return absolute(outputDir);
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
      return p.normalize();
    } catch (InvalidPathException e) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "路径不合法：" + path);
    }
  }

  private static String required(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请指定" + name);
    }
    return value;
  }

  private static int size(String text) {
    try {
      return Integer.parseInt(text.strip());
    } catch (NumberFormatException e) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "缩略图尺寸须为整数：" + text);
    }
  }
}
