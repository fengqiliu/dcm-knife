package io.dcmknife.core.anon;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;

/** 映射表的一行：原值 → 新值。 */
public record AnonMapping(String field, String original, String replacement) {

  /**
   * 映射表写入器：边处理边写，同一组值只写一次。CSV 带 UTF-8 BOM（Excel 能正确显示中文），表头为
   * {@code field,original,replacement}。先写 {@code .part}，{@link #commit()} 时改名为正式文件。
   */
  public static final class Writer implements Closeable {
    private final Path target;
    private final Path part;
    private final BufferedWriter out;
    private final Set<AnonMapping> seen = new HashSet<>();
    private boolean committed;

    public Writer(Path target) throws IOException {
      this.target = target.toAbsolutePath();
      Files.createDirectories(this.target.getParent());
      this.part = this.target.resolveSibling(this.target.getFileName() + ".part");
      this.out = new BufferedWriter(new OutputStreamWriter(Files.newOutputStream(part), StandardCharsets.UTF_8));
      out.write('\uFEFF');
      out.write("field,original,replacement\r\n");
    }

    public synchronized void add(String field, String original, String replacement) throws IOException {
      var row = new AnonMapping(field, original == null ? "" : original, replacement == null ? "" : replacement);
      if (seen.add(row)) {
        out.write(csv(row.field()) + "," + csv(row.original()) + "," + csv(row.replacement()) + "\r\n");
      }
    }

    public Path path() {
      return target;
    }

    public void commit() throws IOException {
      out.close();
      Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
      committed = true;
    }

    @Override
    public void close() throws IOException {
      if (!committed) {
        out.close();
        Files.deleteIfExists(part);
      }
    }

    private static String csv(String v) {
      if (v.indexOf(',') < 0 && v.indexOf('"') < 0 && v.indexOf('\n') < 0 && v.indexOf('\r') < 0) {
        return v;
      }
      return '"' + v.replace("\"", "\"\"") + '"';
    }
  }
}
