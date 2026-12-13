package io.dcmknife.core.stgcmt;

import io.dcmknife.core.qr.QrIndex;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** 存储承诺判定时按 SOP Instance UID 查找已收到的影像。 */
public interface CommitLookup {

  /** 找到的影像：SOP 类和文件位置（文件是否仍在由调用方判断）。 */
  record Found(String sopClassUid, Path path) {}

  Optional<Found> find(String sopInstanceUid);

  /** 按 QR 索引查找，只认 {@code receiveDir} 下的记录；同一 UID 有多条时优先取文件仍在的一条。 */
  static CommitLookup index(QrIndex index, Path receiveDir) {
    return iuid -> {
      var all = index.findBySopInstanceUid(receiveDir, iuid);
      return all.stream().filter(f -> java.nio.file.Files.isRegularFile(f.path())).findFirst()
          .or(() -> all.stream().findFirst());
    };
  }

  /** 本次运行期间收到的影像（{@code --no-index} 时使用），线程安全。 */
  final class Memory implements CommitLookup {
    private final ConcurrentMap<String, Found> map = new ConcurrentHashMap<>();

    public void add(String iuid, String cuid, Path path) {
      map.put(iuid, new Found(cuid, path));
    }

    @Override
    public Optional<Found> find(String sopInstanceUid) {
      return Optional.ofNullable(map.get(sopInstanceUid));
    }
  }
}
