package io.dcmknife.testing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Fragments;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomOutputStream;
import org.dcm4che3.media.DicomDirWriter;

/**
 * 测试用 DICOM 构建器：生成带文件元信息、8×8 像素的显式小端文件。
 *
 * <pre>{@code TestDicom.ct().patient("张三", "P1").write(dir.resolve("a.dcm"));}</pre>
 */
public final class TestDicom {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000L);
  private static final String UID_ROOT = "1.2.826.0.1.3680043.10.1234.";

  private final Attributes attrs = new Attributes();

  private TestDicom(String sopClassUid, String modality) {
    attrs.setString(Tag.SOPClassUID, VR.UI, sopClassUid);
    attrs.setString(Tag.SOPInstanceUID, VR.UI, newUid());
    attrs.setString(Tag.StudyInstanceUID, VR.UI, newUid());
    attrs.setString(Tag.SeriesInstanceUID, VR.UI, newUid());
    attrs.setString(Tag.Modality, VR.CS, modality);
    attrs.setString(Tag.PatientName, VR.PN, "TEST^PATIENT");
    attrs.setString(Tag.PatientID, VR.LO, "TEST001");
    attrs.setString(Tag.StudyDate, VR.DA, "20260101");
    attrs.setString(Tag.AccessionNumber, VR.SH, "ACC001");
    attrs.setInt(Tag.SamplesPerPixel, VR.US, 1);
    attrs.setString(Tag.PhotometricInterpretation, VR.CS, "MONOCHROME2");
    attrs.setInt(Tag.Rows, VR.US, 8);
    attrs.setInt(Tag.Columns, VR.US, 8);
    attrs.setInt(Tag.BitsAllocated, VR.US, 16);
    attrs.setInt(Tag.BitsStored, VR.US, 12);
    attrs.setInt(Tag.HighBit, VR.US, 11);
    attrs.setInt(Tag.PixelRepresentation, VR.US, 0);
    attrs.setBytes(Tag.PixelData, VR.OW, new byte[8 * 8 * 2]);
  }

  public static TestDicom ct() {
    return new TestDicom(UID.CTImageStorage, "CT");
  }

  public static TestDicom mr() {
    return new TestDicom(UID.MRImageStorage, "MR");
  }

  public static String newUid() {
    return UID_ROOT + SEQ.incrementAndGet();
  }

  public TestDicom patient(String name, String id) {
    attrs.setString(Tag.PatientName, VR.PN, name);
    attrs.setString(Tag.PatientID, VR.LO, id);
    return this;
  }

  public TestDicom study(String uid) {
    attrs.setString(Tag.StudyInstanceUID, VR.UI, uid);
    return this;
  }

  public TestDicom series(String uid) {
    attrs.setString(Tag.SeriesInstanceUID, VR.UI, uid);
    return this;
  }

  public TestDicom sop(String uid) {
    attrs.setString(Tag.SOPInstanceUID, VR.UI, uid);
    return this;
  }

  public TestDicom charset(String... codes) {
    attrs.setString(Tag.SpecificCharacterSet, VR.CS, codes);
    return this;
  }

  public TestDicom set(int tag, VR vr, String... values) {
    attrs.setString(tag, vr, values);
    return this;
  }

  public TestDicom privateTag(String creator, int tag, VR vr, String value) {
    attrs.setString(creator, tag, vr, value);
    return this;
  }

  public Attributes attributes() {
    return attrs;
  }

  /** 写出文件（父目录不存在时创建），返回该路径。 */
  public Path write(Path file) {
    return writeAttributes(file, attrs);
  }

  /**
   * 生成 CT 文件，{@code tag} 的值直接写入原始字节 {@code raw}，SpecificCharacterSet 声明为 {@code declaredCharset}
   * （为 null 时不写该 tag）。用来构造"声明编码与实际字节不一致"的文件。
   */
  public static Path writeRawText(Path file, String declaredCharset, int tag, VR vr, byte[] raw) {
    TestDicom d = ct();
    if (declaredCharset != null) {
      d.charset(declaredCharset);
    }
    byte[] even = raw;
    if (raw.length % 2 != 0) {
      even = new byte[raw.length + 1];
      System.arraycopy(raw, 0, even, 0, raw.length);
      even[raw.length] = ' ';
    }
    d.attrs.setBytes(tag, vr, even);
    return d.write(file);
  }

  /** 生成一个空的 DICOMDIR。 */
  public static Path writeDicomdir(Path file) {
    try {
      createParent(file);
      DicomDirWriter.createEmptyDirectory(file.toFile(), newUid(), "TESTFS", null, null);
      return file;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** 读取数据集（含像素数据）。 */
  public static Attributes read(Path file) {
    try (var in = new DicomInputStream(file.toFile())) {
      in.setIncludeBulkData(DicomInputStream.IncludeBulkData.YES);
      in.readFileMetaInformation();
      return in.readDataset();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** 读取文件元信息；没有时返回 null。 */
  public static Attributes readFmi(Path file) {
    try (var in = new DicomInputStream(file.toFile())) {
      return in.readFileMetaInformation();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** 把任意数据集写成带文件元信息的显式小端文件。 */
  public static Path writeAttributes(Path file, Attributes dataset) {
    try {
      createParent(file);
      Attributes fmi = dataset.createFileMetaInformation(UID.ExplicitVRLittleEndian);
      try (var out = new DicomOutputStream(file.toFile())) {
        out.writeDataset(fmi, dataset);
      }
      return file;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * 把数据集写成封装像素文件：{@code PixelData} 换成空偏移表加一个片段 {@code frame}，传输语法为 {@code tsuid}。
   * 用来构造 JPEG、JPEG 2000 等压缩文件。
   */
  public static Path writeEncapsulated(Path file, Attributes dataset, String tsuid, byte[] frame) {
    try {
      createParent(file);
      Attributes ds = new Attributes(dataset);
      ds.remove(Tag.PixelData);
      Fragments fragments = ds.newFragments(Tag.PixelData, VR.OB, 2);
      fragments.add(new byte[0]);
      byte[] even = frame.length % 2 == 0 ? frame : java.util.Arrays.copyOf(frame, frame.length + 1);
      fragments.add(even);
      Attributes fmi = ds.createFileMetaInformation(tsuid);
      try (var out = new DicomOutputStream(file.toFile())) {
        out.writeDataset(fmi, ds);
      }
      return file;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void createParent(Path file) throws IOException {
    Path parent = file.toAbsolutePath().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
  }
}
