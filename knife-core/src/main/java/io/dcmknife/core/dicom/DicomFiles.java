package io.dcmknife.core.dicom;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomInputStream;

/** 输入展开与 DICOM 文件探测。 */
public final class DicomFiles {

  private DicomFiles() {}

  /**
   * 把输入（文件或目录）展开成文件流：目录递归展开，同一目录内按路径排序，惰性遍历（内存只与目录深度和单个目录的条目数有关）。
   * 目录内的符号链接一律跳过，不跟随。输入不存在时立即抛出 {@code FILE_NOT_FOUND}。
   */
  public static Stream<Path> walk(List<Path> inputs) {
    for (Path input : inputs) {
      if (!Files.exists(input)) {
        throw new KnifeException(ErrorCode.FILE_NOT_FOUND, input.toString());
      }
    }
    Iterator<Path> it = new SortedWalker(inputs);
    return StreamSupport.stream(
        Spliterators.spliteratorUnknownSize(it, Spliterator.ORDERED | Spliterator.NONNULL), false);
  }

  /** 探测文件是否为 DICOM。不抛异常：无法识别的文件返回 {@code dicom=false} 并附原因。 */
  public static DicomFileInfo probe(Path path) {
    long size;
    try {
      size = Files.size(path);
    } catch (IOException e) {
      return DicomFileInfo.notDicom(path, 0, "无法读取文件：" + describe(e));
    }
    if (size == 0) {
      return DicomFileInfo.notDicom(path, 0, "空文件（0 字节）");
    }
    try (DicomInputStream dis = DicomInputStream.createWithLimitFromFileLength(path.toFile())) {
      Attributes fmi = dis.readFileMetaInformation();
      String ts = dis.getTransferSyntax();
      String cuid;
      String iuid;
      if (fmi != null && fmi.containsValue(Tag.MediaStorageSOPClassUID)) {
        cuid = fmi.getString(Tag.MediaStorageSOPClassUID);
        iuid = fmi.getString(Tag.MediaStorageSOPInstanceUID);
        ts = fmi.getString(Tag.TransferSyntaxUID, ts);
      } else {
        Attributes ds = dis.readDatasetUntilPixelData();
        cuid = ds.getString(Tag.SOPClassUID);
        iuid = ds.getString(Tag.SOPInstanceUID);
      }
      if (cuid == null || cuid.isBlank()) {
        return DicomFileInfo.notDicom(path, size, "缺少 SOP Class UID，无法识别为 DICOM 对象");
      }
      boolean dicomdir = UID.MediaStorageDirectoryStorage.equals(cuid);
      return new DicomFileInfo(path, true, cuid, iuid, ts, dicomdir, size, null);
    } catch (IOException | RuntimeException e) {
      return DicomFileInfo.notDicom(path, size, "无法解析为 DICOM：" + describe(e));
    }
  }

  private static String describe(Exception e) {
    return e.getMessage() == null || e.getMessage().isBlank()
        ? e.getClass().getSimpleName()
        : e.getMessage();
  }

  /** 深度优先、同级排序的惰性遍历。 */
  private static final class SortedWalker implements Iterator<Path> {
    private final Deque<Iterator<Path>> stack = new ArrayDeque<>();
    private Path next;

    SortedWalker(List<Path> inputs) {
      stack.push(inputs.iterator());
    }

    @Override
    public boolean hasNext() {
      while (next == null && !stack.isEmpty()) {
        Iterator<Path> top = stack.peek();
        if (!top.hasNext()) {
          stack.pop();
          continue;
        }
        Path p = top.next();
        boolean topLevel = stack.size() == 1;
        if (!topLevel && Files.isSymbolicLink(p)) {
          continue;
        }
        if (Files.isDirectory(p)) {
          stack.push(sortedChildren(p).iterator());
        } else if (topLevel || Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
          next = p;
        }
      }
      return next != null;
    }

    @Override
    public Path next() {
      if (!hasNext()) {
        throw new NoSuchElementException();
      }
      Path p = next;
      next = null;
      return p;
    }

    private static List<Path> sortedChildren(Path dir) {
      try (Stream<Path> children = Files.list(dir)) {
        return children.sorted().toList();
      } catch (IOException e) {
        throw new KnifeException(ErrorCode.IO_ERROR, "无法列出目录 " + dir, e);
      }
    }
  }
}
