package io.dcmknife.core.qr;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * QR SCP 的本地索引（SQLite，WAL 模式）。每个实例一行，{@code header} 存去掉像素等大数据后的数据集。
 * 同步按路径、大小和修改时间增量进行；{@link #put} 供 Storage SCP 收图后立即写入。
 *
 * <p>同一进程内对连接的访问由锁串行化；解析文件在锁外进行。跨进程并发依靠 SQLite 的 busy_timeout。
 */
public final class QrIndex implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(QrIndex.class);
  static final int BATCH = 500;
  /**
   * 自动检查点页数（WAL 约 40 MB）。SQLite 默认 1000 页：逐个收图时每隔一百多个文件就要写回随机页并 fsync，
   * 在机械硬盘上成为接收的主要耗时。提交本身不变，写入后立即可查；断电最多丢失最近的记录，重新同步即可补齐。
   */
  private static final int AUTO_CHECKPOINT = 10_000;
  private static final String SCHEMA = "2";

  private final Path file;
  private final Connection conn;
  private final ReentrantLock lock = new ReentrantLock();

  /** 在锁内使用索引连接的读操作。 */
  @FunctionalInterface
  public interface SqlFunction<T> {
    T apply(Connection c) throws Exception;
  }

  private QrIndex(Path file, Connection conn) {
    this.file = file;
    this.conn = conn;
  }

  /** 打开（必要时创建）索引库，开启 WAL 与 busy_timeout；schema 版本不同时重建（索引可随时从文件恢复）。 */
  public static QrIndex open(Path dbFile) {
    Connection c = null;
    try {
      Files.createDirectories(dbFile.toAbsolutePath().getParent());
      c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
      try (var st = c.createStatement()) {
        st.execute("PRAGMA busy_timeout=5000");
        st.execute("PRAGMA journal_mode=WAL");
        st.execute("PRAGMA synchronous=NORMAL");
        st.execute("PRAGMA wal_autocheckpoint=" + AUTO_CHECKPOINT);
        st.execute("CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT)");
        String version = null;
        try (var rs = st.executeQuery("SELECT value FROM meta WHERE key='schema'")) {
          if (rs.next()) {
            version = rs.getString(1);
          }
        }
        if (!SCHEMA.equals(version)) {
          st.execute("DROP TABLE IF EXISTS instance");
        }
        st.execute("""
            CREATE TABLE IF NOT EXISTS instance(
              path TEXT PRIMARY KEY, size INTEGER NOT NULL, mtime INTEGER NOT NULL,
              patient_id TEXT NOT NULL, study_iuid TEXT NOT NULL, series_iuid TEXT NOT NULL,
              sop_iuid TEXT NOT NULL, sop_cuid TEXT NOT NULL, ts TEXT NOT NULL, modality TEXT,
              header BLOB NOT NULL)""");
        st.execute("CREATE INDEX IF NOT EXISTS instance_patient ON instance(patient_id)");
        st.execute("CREATE INDEX IF NOT EXISTS instance_study ON instance(study_iuid)");
        st.execute("CREATE INDEX IF NOT EXISTS instance_series ON instance(series_iuid)");
        st.execute("CREATE INDEX IF NOT EXISTS instance_sop ON instance(sop_iuid)");
        st.execute("INSERT OR REPLACE INTO meta(key, value) VALUES ('schema', '" + SCHEMA + "')");
      }
      return new QrIndex(dbFile, c);
    } catch (IOException | SQLException e) {
      if (c != null) {
        try {
          c.close();
        } catch (SQLException ignored) {
          // 已经在报告打开失败
        }
      }
      throw new KnifeException(ErrorCode.IO_ERROR, "无法打开索引库 " + dbFile + "：" + e.getMessage(), e)
          .withHint("确认 data 目录可写、没有被其他程序独占；索引库损坏时可删除 index.db 后重新索引");
    }
  }

  public Path file() {
    return file;
  }

  /**
   * 同步 {@code root} 下的全部文件：新增和变化的重新解析，消失的删除。每处理 {@value #BATCH} 个文件提交一次并回调进度，
   * 结束时再回调一次（{@code done=true}）。{@code cancelled} 在读取每个文件前检查，取消时提交已解析的文件，不删除记录。
   *
   * <p>同步期间暂停自动检查点，结束（含取消和失败）时恢复并做一次检查点、截断 WAL。逐批检查点会随库变大反复写回
   * 随机页并 fsync，在普通磁盘上让十万文件的首次索引超过半小时；提交仍按 {@code synchronous=NORMAL} 保证一致性。
   */
  public IndexProgress sync(Path root, Consumer<IndexProgress> listener, BooleanSupplier cancelled) {
    long start = System.nanoTime();
    String rootKey = rootKey(root, true);
    withLock(c -> pragma(c, "PRAGMA wal_autocheckpoint=0"));
    IndexProgress result;
    try {
      result = walk(rootKey, start, listener, cancelled);
    } finally {
      checkpoint();
    }
    if (!result.done()) {
      return result;
    }
    result = new IndexProgress(result.scanned(), result.indexed(), result.unchanged(), result.removed(),
        result.failed(), ms(start), true);
    listener.accept(result);
    return result;
  }

  /** 恢复自动检查点并把 WAL 写回主库；被其他进程的读事务挡住时只记日志，留给下一次检查点。 */
  private void checkpoint() {
    try {
      withLock(c -> {
        pragma(c, "PRAGMA wal_autocheckpoint=" + AUTO_CHECKPOINT);
        return pragma(c, "PRAGMA wal_checkpoint(TRUNCATE)");
      });
    } catch (KnifeException e) {
      LOG.warn("索引检查点未完成：{}", e.getMessage());
    }
  }

  private static Void pragma(Connection c, String sql) throws SQLException {
    try (var st = c.createStatement()) {
      st.execute(sql);
    }
    return null;
  }

  private IndexProgress walk(String rootKey, long start, Consumer<IndexProgress> listener,
      BooleanSupplier cancelled) {
    Map<String, long[]> known = read(c -> loadKnown(c, rootKey));
    var walk = new Walk(rootKey, known, listener, cancelled, start);
    try {
      // walkFileTree：无法打开的目录回调 visitFileFailed，计入 failed 后继续；不跟随符号链接
      Files.walkFileTree(Path.of(rootKey), walk);
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法遍历目录 " + rootKey + "：" + e.getMessage(), e);
    }
    if (walk.stopped || cancelled.getAsBoolean()) {
      walk.flush();
      return walk.progress(false);
    }
    Set<String> seen = walk.seen;
    long scanned = walk.scanned;
    long indexed = walk.indexed;
    long unchanged = walk.unchanged;
    long failed = walk.failed;
    walk.flush();
    List<String> gone = known.keySet().stream().filter(k -> !seen.contains(k)).toList();
    delete(gone);
    return new IndexProgress(scanned, indexed, unchanged, gone.size(), failed, ms(start), true);
  }

  /** 写入或替换单个文件的记录（Storage SCP 收图后调用）；文件已无法解析时删除旧记录。失败只记日志。 */
  public void put(Path root, Path file) {
    try {
      Path real = file.toRealPath();
      Row row = parse(rootKey(root, true), real, Files.size(real), Files.getLastModifiedTime(real).toMillis());
      if (row != null) {
        write(List.of(row));
      } else {
        delete(List.of(real.toString()));
      }
    } catch (IOException | RuntimeException e) {
      LOG.warn("无法把 {} 写入索引：{}", file, e.getMessage());
    }
  }

  public long count(Path root) {
    String rootKey = rootKey(root, false);
    return read(c -> {
      try (var st = c.prepareStatement("SELECT COUNT(*) FROM instance WHERE " + UNDER)) {
        bindUnder(st, 1, rootKey);
        try (var rs = st.executeQuery()) {
          rs.next();
          return rs.getLong(1);
        }
      }
    });
  }

  /**
   * 按 SOP Instance UID 查找 {@code root} 下的记录（走 {@code instance_sop} 索引，不做全表扫描）。
   * 不检查文件是否仍在。
   */
  public List<io.dcmknife.core.stgcmt.CommitLookup.Found> findBySopInstanceUid(Path root, String sopIuid) {
    return sopLookup(root).apply(sopIuid);
  }

  /** 与 {@link #findBySopInstanceUid} 相同，但目录写法只解析一次，供一次请求中逐个查找大量实例。 */
  public java.util.function.Function<String, List<io.dcmknife.core.stgcmt.CommitLookup.Found>> sopLookup(
      Path root) {
    String rootKey = rootKey(root, false);
    return sopIuid -> read(c -> {
      List<io.dcmknife.core.stgcmt.CommitLookup.Found> out = new ArrayList<>();
      try (var st = c.prepareStatement(
          "SELECT sop_cuid, path FROM instance INDEXED BY instance_sop WHERE sop_iuid = ? AND " + UNDER)) {
        st.setString(1, sopIuid);
        bindUnder(st, 2, rootKey);
        try (var rs = st.executeQuery()) {
          while (rs.next()) {
            out.add(new io.dcmknife.core.stgcmt.CommitLookup.Found(rs.getString(1), Path.of(rs.getString(2))));
          }
        }
      }
      return out;
    });
  }

  /** 在锁内使用连接执行只读操作。 */
  public <T> T read(SqlFunction<T> fn) {
    return withLock(fn);
  }

  /** 按路径前缀划定目录范围：子目录中的文件（如 Storage 收到的）对父目录可见，同名前缀的兄弟目录不包含在内。 */
  static final String UNDER = "path >= ? AND path < ?";

  /** 绑定 {@link #UNDER} 的两个参数，返回下一个参数位置。 */
  static int bindUnder(PreparedStatement st, int at, String rootKey) throws SQLException {
    char sep = java.io.File.separatorChar;
    String lo = rootKey.endsWith(String.valueOf(sep)) ? rootKey : rootKey + sep;
    String hi = lo.substring(0, lo.length() - 1) + (char) (sep + 1);
    st.setString(at, lo);
    st.setString(at + 1, hi);
    return at + 2;
  }

  /** 索引中记录的根目录写法：存在时取真实路径（消除 8.3 短路径和符号链接差异）。 */
  static String rootKey(Path root, boolean mustExist) {
    try {
      return root.toRealPath().toString();
    } catch (IOException e) {
      if (mustExist) {
        throw new KnifeException(ErrorCode.FILE_NOT_FOUND, root.toString(), e)
            .withHint("确认要索引的目录存在");
      }
      return root.toAbsolutePath().normalize().toString();
    }
  }

  static byte[] encode(Attributes attrs) {
    var out = new ByteArrayOutputStream();
    try (var dos = new DicomOutputStream(out, UID.ExplicitVRLittleEndian)) {
      dos.writeDataset(null, attrs);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  public static Attributes decode(byte[] bytes) {
    try (var in = new DicomInputStream(new ByteArrayInputStream(bytes), UID.ExplicitVRLittleEndian)) {
      return in.readDataset();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public void close() {
    lock.lock();
    try {
      conn.close();
    } catch (SQLException e) {
      LOG.warn("关闭索引库失败：{}", e.getMessage());
    } finally {
      lock.unlock();
    }
  }

  /** 一次同步的遍历状态：逐个文件比较或解析，每 {@value #BATCH} 个文件提交一次。 */
  private final class Walk extends java.nio.file.SimpleFileVisitor<Path> {
    final String root;
    final Map<String, long[]> known;
    final Consumer<IndexProgress> listener;
    final BooleanSupplier cancelled;
    final long start;
    final Set<String> seen = new HashSet<>();
    /** 索引库自己的文件（目录包含 data/index.db 时）：跳过，不计入扫描和失败。 */
    final Set<String> own = ownFiles();
    final List<Row> pending = new ArrayList<>();
    /** 索引中已有、但改动后无法再解析的文件：旧记录随下一批提交删除。 */
    final List<String> stale = new ArrayList<>();
    long scanned;
    long indexed;
    long unchanged;
    long failed;
    int inBatch;
    boolean stopped;

    Walk(String root, Map<String, long[]> known, Consumer<IndexProgress> listener, BooleanSupplier cancelled,
        long start) {
      this.root = root;
      this.known = known;
      this.listener = listener;
      this.cancelled = cancelled;
      this.start = start;
    }

    IndexProgress progress(boolean done) {
      return new IndexProgress(scanned, indexed, unchanged, 0, failed, ms(start), done);
    }

    @Override
    public java.nio.file.FileVisitResult visitFile(Path f, java.nio.file.attribute.BasicFileAttributes attrs) {
      if (cancelled.getAsBoolean()) {
        stopped = true;
        return java.nio.file.FileVisitResult.TERMINATE;
      }
      if (!attrs.isRegularFile() || f.getFileName().toString().endsWith(".part") || own.contains(f.toString())) {
        return java.nio.file.FileVisitResult.CONTINUE;
      }
      scanned++;
      inBatch++;
      String key = f.toString();
      seen.add(key);
      try {
        long size = attrs.size();
        long mtime = attrs.lastModifiedTime().toMillis();
        long[] old = known.get(key);
        if (old != null && old[0] == size && old[1] == mtime) {
          unchanged++;
        } else {
          Row row = parse(root, f, size, mtime);
          if (row == null) {
            failed++;
            if (old != null) {
              stale.add(key);
            }
          } else {
            pending.add(row);
            indexed++;
          }
        }
      } catch (IOException | RuntimeException e) {
        LOG.debug("索引跳过 {}：{}", f, e.getMessage());
        failed++;
        if (known.containsKey(key)) {
          stale.add(key);
        }
      }
      if (inBatch == BATCH) {
        flush();
        inBatch = 0;
        listener.accept(progress(false));
        if (cancelled.getAsBoolean()) {
          stopped = true;
          return java.nio.file.FileVisitResult.TERMINATE;
        }
      }
      return java.nio.file.FileVisitResult.CONTINUE;
    }

    /** 提交已解析的记录并删除失效的旧记录。 */
    void flush() {
      write(pending);
      pending.clear();
      delete(stale);
      stale.clear();
    }

    @Override
    public java.nio.file.FileVisitResult visitFileFailed(Path f, IOException e) {
      LOG.warn("索引跳过无法读取的 {}：{}", f, e.getMessage());
      failed++;
      return java.nio.file.FileVisitResult.CONTINUE;
    }
  }

  /** 索引库及其 WAL、共享内存和回滚日志文件的真实路径写法，与遍历得到的路径可直接比较。 */
  private Set<String> ownFiles() {
    String db;
    try {
      db = file.toRealPath().toString();
    } catch (IOException e) {
      db = file.toAbsolutePath().normalize().toString();
    }
    return Set.of(db, db + "-wal", db + "-shm", db + "-journal");
  }

  private record Row(String path, long size, long mtime, String patientId, String study,
      String series, String sop, String cuid, String ts, String modality, byte[] header) {}

  /**
   * 只读文件头（跳过像素等大数据）；缺少检索所需的 UID 时返回 null。读取按文件大小限制：损坏的长度字段超出文件
   * 剩余字节时立即失败，不按声明长度分配内存（默认会先分配 64 MB）。
   */
  private static Row parse(String root, Path f, long size, long mtime) throws IOException {
    if (size == 0) {
      return null;
    }
    try (var dis = DicomInputStream.createWithLimitFromFileLength(f.toFile())) {
      dis.setIncludeBulkData(DicomInputStream.IncludeBulkData.NO);
      Attributes fmi = dis.readFileMetaInformation();
      Attributes ds = dis.readDatasetUntilPixelData();
      ds.remove(Tag.PixelData);
      String cuid = fmi != null && fmi.containsValue(Tag.MediaStorageSOPClassUID)
          ? fmi.getString(Tag.MediaStorageSOPClassUID) : ds.getString(Tag.SOPClassUID);
      String iuid = fmi != null && fmi.containsValue(Tag.MediaStorageSOPInstanceUID)
          ? fmi.getString(Tag.MediaStorageSOPInstanceUID) : ds.getString(Tag.SOPInstanceUID);
      String study = ds.getString(Tag.StudyInstanceUID);
      String series = ds.getString(Tag.SeriesInstanceUID);
      if (cuid == null || iuid == null || study == null || series == null
          || UID.MediaStorageDirectoryStorage.equals(cuid)) {
        return null;
      }
      return new Row(f.toString(), size, mtime, ds.getString(Tag.PatientID, ""), study, series, iuid, cuid,
          dis.getTransferSyntax(), ds.getString(Tag.Modality), encode(ds));
    } catch (IOException | RuntimeException e) {
      LOG.debug("无法解析 {}：{}", f, e.getMessage());
      return null;
    }
  }

  private void write(List<Row> rows) {
    if (rows.isEmpty()) {
      return;
    }
    withLock(c -> {
      try (PreparedStatement st = c.prepareStatement("""
          INSERT OR REPLACE INTO instance(path, size, mtime, patient_id, study_iuid, series_iuid, sop_iuid,
            sop_cuid, ts, modality, header) VALUES (?,?,?,?,?,?,?,?,?,?,?)""")) {
        c.setAutoCommit(false);
        for (Row r : rows) {
          st.setString(1, r.path());
          st.setLong(2, r.size());
          st.setLong(3, r.mtime());
          st.setString(4, r.patientId());
          st.setString(5, r.study());
          st.setString(6, r.series());
          st.setString(7, r.sop());
          st.setString(8, r.cuid());
          st.setString(9, r.ts());
          st.setString(10, r.modality());
          st.setBytes(11, r.header());
          st.addBatch();
        }
        st.executeBatch();
        c.commit();
      } catch (SQLException e) {
        c.rollback();
        throw e;
      } finally {
        c.setAutoCommit(true);
      }
      return null;
    });
  }

  private void delete(List<String> paths) {
    if (paths.isEmpty()) {
      return;
    }
    withLock(c -> {
      try (var st = c.prepareStatement("DELETE FROM instance WHERE path = ?")) {
        c.setAutoCommit(false);
        for (String k : paths) {
          st.setString(1, k);
          st.addBatch();
        }
        st.executeBatch();
        c.commit();
      } catch (SQLException e) {
        c.rollback();
        throw e;
      } finally {
        c.setAutoCommit(true);
      }
      return null;
    });
  }

  private static Map<String, long[]> loadKnown(Connection c, String root) throws SQLException {
    Map<String, long[]> known = new HashMap<>();
    try (var st = c.prepareStatement("SELECT path, size, mtime FROM instance WHERE " + UNDER)) {
      bindUnder(st, 1, root);
      try (var rs = st.executeQuery()) {
        while (rs.next()) {
          known.put(rs.getString(1), new long[] {rs.getLong(2), rs.getLong(3)});
        }
      }
    }
    return known;
  }

  private <T> T withLock(SqlFunction<T> fn) {
    lock.lock();
    try {
      return fn.apply(conn);
    } catch (KnifeException e) {
      throw e;
    } catch (Exception e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "索引库操作失败：" + e.getMessage(), e)
          .withHint("索引库损坏时可删除 " + file.getFileName() + " 后重新索引");
    } finally {
      lock.unlock();
    }
  }

  private static long ms(long start) {
    return (System.nanoTime() - start) / 1_000_000;
  }
}
