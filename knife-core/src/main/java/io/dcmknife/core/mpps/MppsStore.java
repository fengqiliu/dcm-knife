package io.dcmknife.core.mpps;

import io.dcmknife.core.dicom.FileWriteSupport;
import io.dcmknife.core.dicom.PathNames;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomOutputStream;
import org.dcm4che3.net.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MPPS 的保存与状态机：内存中按 SOP Instance UID 保存合并后的内容，每次变更后写入目录下的
 * {@code <安全文件名>.dcm}；创建时读入目录中已有的 MPPS。按 PS3.4 F.7 的规定拒绝重复创建、非法状态和修改已结束的
 * MPPS；其余内容问题不在这里处理。
 *
 * <p>保存的内容统一转换为 UTF-8（ISO_IR 192），N-SET 与 N-CREATE 的字符集不同时合并后仍正确。
 */
public final class MppsStore {
  private static final Logger LOG = LoggerFactory.getLogger(MppsStore.class);
  public static final String IN_PROGRESS = "IN PROGRESS";
  public static final String COMPLETED = "COMPLETED";
  public static final String DISCONTINUED = "DISCONTINUED";
  private static final Set<String> STATES = Set.of(IN_PROGRESS, COMPLETED, DISCONTINUED);
  /** 已结束的 MPPS 不能再修改。 */
  public static final int MAY_NO_LONGER_BE_UPDATED = 0xA310;

  /**
   * 一次 N-CREATE/N-SET 的结果。
   *
   * @param status DIMSE 状态，0 为成功
   * @param errorId 失败时附带的 Error ID，没有时为 null
   * @param messageZh 失败时的中文原因，成功时为 null
   * @param merged 成功时为合并后的内容；失败时为当前已保存的内容（没有时为 null）
   */
  public record Result(int status, Integer errorId, String messageZh, Attributes merged) {
    public boolean ok() {
      return status == Status.Success;
    }
  }

  private final Path dir;
  private final Map<String, Attributes> items = new LinkedHashMap<>();

  public MppsStore(Path dir) {
    this.dir = dir;
    load();
  }

  public Path dir() {
    return dir;
  }

  public synchronized int size() {
    return items.size();
  }

  public synchronized Optional<Attributes> get(String iuid) {
    Attributes a = items.get(iuid);
    return a == null ? Optional.empty() : Optional.of(new Attributes(a));
  }

  public synchronized Result create(String iuid, Attributes attrs) {
    if (items.containsKey(iuid)) {
      return new Result(Status.DuplicateSOPinstance, null,
          "MPPS " + iuid + " 已经创建过，不能重复 N-CREATE；设备可能重发了请求或复用了 UID", new Attributes(items.get(iuid)));
    }
    String state = attrs.getString(Tag.PerformedProcedureStepStatus);
    if (!IN_PROGRESS.equals(state)) {
      return new Result(Status.InvalidAttributeValue, null,
          "N-CREATE 的 Performed Procedure Step Status 必须为 IN PROGRESS，设备发的是 " + quote(state), null);
    }
    Attributes merged = utf8(attrs);
    write(iuid, merged);
    items.put(iuid, merged);
    return new Result(Status.Success, null, null, new Attributes(merged));
  }

  public synchronized Result set(String iuid, Attributes mods) {
    Attributes current = items.get(iuid);
    if (current == null) {
      return new Result(Status.NoSuchObjectInstance, null,
          "没有 UID 为 " + iuid + " 的 MPPS：设备可能没有先发 N-CREATE，或 N-CREATE 发往了其他系统", null);
    }
    String state = current.getString(Tag.PerformedProcedureStepStatus);
    if (COMPLETED.equals(state) || DISCONTINUED.equals(state)) {
      return new Result(Status.ProcessingFailure, MAY_NO_LONGER_BE_UPDATED,
          "MPPS " + iuid + " 已是 " + state + "，按标准不能再修改", new Attributes(current));
    }
    if (mods.contains(Tag.PerformedProcedureStepStatus)) {
      String next = mods.getString(Tag.PerformedProcedureStepStatus);
      if (!STATES.contains(next)) {
        return new Result(Status.InvalidAttributeValue, null,
            "Performed Procedure Step Status 只能为 IN PROGRESS、COMPLETED 或 DISCONTINUED，设备发的是 " + quote(next),
            new Attributes(current));
      }
    }
    Attributes merged = new Attributes(current);
    // N-SET 中出现的属性整体替换原值（序列也整体替换）
    merged.addAll(utf8(mods));
    write(iuid, merged);
    items.put(iuid, merged);
    return new Result(Status.Success, null, null, new Attributes(merged));
  }

  /** 解码原字符集下的文本，统一为 UTF-8。 */
  static Attributes utf8(Attributes attrs) {
    Attributes copy = new Attributes(attrs);
    copy.setSpecificCharacterSet("ISO_IR 192");
    return copy;
  }

  /** 文件名：UID 本身可作文件名时直接用；否则换成安全字符并附上 UID 的摘要，避免穿越目录和重名。 */
  static String fileName(String iuid) {
    String safe = PathNames.safeSegment(iuid);
    if (safe.equals(iuid) && !iuid.startsWith(".")) {
      return iuid + ".dcm";
    }
    try {
      byte[] h = MessageDigest.getInstance("SHA-256").digest(iuid.getBytes(StandardCharsets.UTF_8));
      return safe.replace('.', '_') + "-" + HexFormat.of().formatHex(h, 0, 8) + ".dcm";
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private void write(String iuid, Attributes merged) {
    Path target = dir.resolve(fileName(iuid));
    Attributes fmi = Attributes.createFileMetaInformation(iuid, UID.ModalityPerformedProcedureStep,
        UID.ExplicitVRLittleEndian);
    try {
      Files.createDirectories(dir);
      FileWriteSupport.writeAtomically(target, out -> {
        try (var dos = new DicomOutputStream(out, UID.ExplicitVRLittleEndian)) {
          dos.writeDataset(fmi, merged);
        }
      });
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "保存 MPPS 到 " + target + " 失败：" + e.getMessage(), e)
          .withHint("确认 MPPS 目录可写");
    }
  }

  private void load() {
    if (!Files.isDirectory(dir)) {
      return;
    }
    try (var files = Files.list(dir)) {
      for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".dcm")).sorted().toList()) {
        try (var in = new DicomInputStream(f.toFile())) {
          Attributes fmi = in.readFileMetaInformation();
          String iuid = fmi == null ? null : fmi.getString(Tag.MediaStorageSOPInstanceUID);
          if (iuid != null) {
            items.put(iuid, utf8(in.readDataset()));
          }
        } catch (IOException | RuntimeException e) {
          LOG.warn("跳过无法读取的 MPPS 文件 {}：{}", f, e.getMessage());
        }
      }
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "读取 MPPS 目录 " + dir + " 失败：" + e.getMessage(), e);
    }
  }

  private static String quote(String s) {
    return s == null ? "空值" : "\"" + s + "\"";
  }
}
