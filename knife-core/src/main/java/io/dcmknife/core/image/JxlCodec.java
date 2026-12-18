package io.dcmknife.core.image;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.awt.image.Raster;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.imageio.codec.Transcoder;
import org.dcm4che3.imageio.codec.TransferSyntaxType;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomOutputStream;

/** JPEG XL 无损压缩（{@code 1.2.840.10008.1.2.4.110}），使用 dcm4che 和发行包自带的 OpenCV 原生库。 */
final class JxlCodec implements LosslessCodec {
  /** (0028,0004) CS 的值：显式 VR 下前面是 4 字节 tag、2 字节 VR 和 2 字节长度。 */
  private static final int SHORT_VR_HEADER = 8;
  private static final byte[] XYB = "XYB ".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] RGB = "RGB ".getBytes(StandardCharsets.US_ASCII);

  /** 实际压缩并核对一张 8×8 的合成图，原生库缺失、不完整或平台不符都能发现。 */
  @Override
  public void checkAvailable() {
    Path source = null;
    Path compressed = null;
    try {
      source = tempFile();
      compressed = tempFile();
      writeSample(source);
      try (OutputStream out = Files.newOutputStream(compressed)) {
        compress(source, out);
      }
      finish(compressed);
      if (!samePixels(source, compressed)) {
        throw new KnifeException(ErrorCode.CODEC_UNAVAILABLE, "自检时还原的像素不一致");
      }
    } catch (KnifeException e) {
      throw e;
    } catch (LinkageError | IOException | RuntimeException e) {
      throw new KnifeException(ErrorCode.CODEC_UNAVAILABLE, e.getMessage(), e);
    } finally {
      deleteQuietly(source);
      deleteQuietly(compressed);
    }
  }

  @Override
  public void compress(Path source, OutputStream out) throws IOException {
    // 直接写到调用方的临时文件，不经过系统临时目录：被中断时不会把患者信息留在用户不知道的地方
    try (Transcoder transcoder = new Transcoder(source.toFile())) {
      transcoder.setIncludeFileMetaInformation(true);
      transcoder.setDestinationTransferSyntax(UID.JPEGXLLossless);
      transcoder.setCloseOutputStream(false);
      transcoder.transcode((t, dataset) -> out);
    }
  }

  @Override
  public void finish(Path compressed) throws IOException {
    labelRgb(compressed);
  }

  /** RLE、HTJ2K 的解码器不在发行包中；Deflated 文件不能随机访问，dcm4che 的图像解码器读不了。 */
  @Override
  public boolean canDecode(String tsuid) {
    if (UID.DeflatedExplicitVRLittleEndian.equals(tsuid)) {
      return false;
    }
    return TransferSyntaxType.forUID(tsuid) == TransferSyntaxType.NATIVE || ThumbnailService.canDecode(tsuid);
  }

  /**
   * dcm4che 把彩色图的 PhotometricInterpretation 一律写成 XYB，而无损码流保存的是 RGB（DICOM PS3.5 8.2.15 要求两者一致）。
   * 它在 {@link Transcoder.Handler} 回调之后才改这个值，所以只能在写完后原位改正；两个值等长，只改数据集顶层。
   */
  static void labelRgb(Path file) throws IOException {
    long position;
    try (DicomInputStream in = new DicomInputStream(file.toFile())) {
      in.readDataset(dis -> dis.level() == 0 && dis.tag() == Tag.PhotometricInterpretation);
      if (in.tag() != Tag.PhotometricInterpretation) {
        return;
      }
      position = in.getTagPosition() + SHORT_VR_HEADER;
    }
    try (RandomAccessFile raw = new RandomAccessFile(file.toFile(), "rw")) {
      byte[] value = new byte[XYB.length];
      raw.seek(position);
      raw.readFully(value);
      if (java.util.Arrays.equals(value, XYB)) {
        raw.seek(position);
        raw.write(RGB);
      }
    }
  }

  /** 逐帧解码比较，内存中只保留当前一帧；比较整个存储单元，未使用的高位（如旧式叠加层）有差异也算不同。 */
  @Override
  public boolean samePixels(Path source, Path compressed) throws IOException {
    ImageReader a = dicomReader();
    ImageReader b = dicomReader();
    try (ImageInputStream ia = ImageIO.createImageInputStream(source.toFile());
        ImageInputStream ib = ImageIO.createImageInputStream(compressed.toFile())) {
      a.setInput(ia);
      b.setInput(ib);
      int frames = a.getNumImages(true);
      if (frames != b.getNumImages(true)) {
        return false;
      }
      for (int i = 0; i < frames; i++) {
        if (!same(a.readRaster(i, null), b.readRaster(i, null))) {
          return false;
        }
      }
      return true;
    } finally {
      a.dispose();
      b.dispose();
    }
  }

  private static boolean same(Raster a, Raster b) {
    int width = a.getWidth();
    if (width != b.getWidth() || a.getHeight() != b.getHeight() || a.getNumBands() != b.getNumBands()
        || bits(a) != bits(b)) {
      return false;
    }
    // 有符号数据在两个解码器中可能分别以有符号和无符号类型返回，只比较存储的位
    int mask = (1 << bits(a)) - 1;
    int[] rowA = null;
    int[] rowB = null;
    for (int y = 0; y < a.getHeight(); y++) {
      rowA = a.getPixels(a.getMinX(), a.getMinY() + y, width, 1, rowA);
      rowB = b.getPixels(b.getMinX(), b.getMinY() + y, width, 1, rowB);
      for (int i = 0; i < rowA.length; i++) {
        if (((rowA[i] ^ rowB[i]) & mask) != 0) {
          return false;
        }
      }
    }
    return true;
  }

  private static int bits(Raster r) {
    return java.awt.image.DataBuffer.getDataTypeSize(r.getDataBuffer().getDataType());
  }

  private static ImageReader dicomReader() {
    Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("DICOM");
    if (!readers.hasNext()) {
      throw new KnifeException(ErrorCode.INTERNAL_ERROR, "找不到 DICOM 图像解码器（dcm4che-imageio 未加载）");
    }
    return readers.next();
  }

  private static void writeSample(Path file) throws IOException {
    byte[] pixels = new byte[8 * 8 * 2];
    for (int i = 0; i < pixels.length; i++) {
      pixels[i] = (byte) (i * 37);
    }
    var ds = new Attributes();
    ds.setString(Tag.SOPClassUID, VR.UI, UID.SecondaryCaptureImageStorage);
    ds.setString(Tag.SOPInstanceUID, VR.UI, "2.25.1");
    ds.setInt(Tag.SamplesPerPixel, VR.US, 1);
    ds.setString(Tag.PhotometricInterpretation, VR.CS, "MONOCHROME2");
    ds.setInt(Tag.Rows, VR.US, 8);
    ds.setInt(Tag.Columns, VR.US, 8);
    ds.setInt(Tag.BitsAllocated, VR.US, 16);
    ds.setInt(Tag.BitsStored, VR.US, 16);
    ds.setInt(Tag.HighBit, VR.US, 15);
    ds.setInt(Tag.PixelRepresentation, VR.US, 0);
    ds.setBytes(Tag.PixelData, VR.OW, pixels);
    try (DicomOutputStream out = new DicomOutputStream(file.toFile())) {
      out.writeDataset(ds.createFileMetaInformation(UID.ExplicitVRLittleEndian), ds);
    }
  }

  private static Path tempFile() throws IOException {
    return Files.createTempFile("dcmknife-jxl-", ".tmp");
  }

  private static void deleteQuietly(Path file) {
    if (file != null) {
      try {
        Files.deleteIfExists(file);
      } catch (IOException e) {
        file.toFile().deleteOnExit();
      }
    }
  }
}
