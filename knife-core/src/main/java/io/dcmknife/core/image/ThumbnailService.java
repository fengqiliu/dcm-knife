package io.dcmknife.core.image;

import io.dcmknife.core.dicom.DicomFileInfo;
import io.dcmknife.core.dicom.DicomFiles;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.imageio.codec.ImageReaderFactory;
import org.dcm4che3.imageio.codec.TransferSyntaxType;
import org.dcm4che3.imageio.plugins.dcm.DicomImageReadParam;
import org.dcm4che3.io.DicomInputStream;

/**
 * 缩略图：解码首帧，应用文件自带的默认窗宽窗位，等比缩小后输出 PNG。
 *
 * <p>未压缩、RLE 和标准 JPEG（基线 8 位）用纯 Java 解码；dcm4che 默认把 JPEG 映射到 OpenCV，这里改用 JDK 自带的 JPEG
 * 解码器。发行包另带 OpenCV 解码插件，其他压缩格式没有可用的解码器时报 {@link ErrorCode#PREVIEW_UNSUPPORTED}。
 */
public final class ThumbnailService {
  public static final int DEFAULT_SIZE = 256;
  static final int MIN_SIZE = 32;
  static final int MAX_SIZE = 1024;
  private static final String JDK_JPEG_READER = "com.sun.imageio.plugins.jpeg.JPEGImageReader";

  static {
    ImageReaderFactory.getDefault().put(UID.JPEGBaseline8Bit,
        new ImageReaderFactory.ImageReaderParam("jpeg", JDK_JPEG_READER, null, new String[0]));
  }

  public byte[] png(Path file, int maxSize) {
    if (maxSize < MIN_SIZE || maxSize > MAX_SIZE) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
          "缩略图尺寸须在 " + MIN_SIZE + "–" + MAX_SIZE + " 之间，当前为 " + maxSize);
    }
    if (!Files.isRegularFile(file)) {
      throw new KnifeException(ErrorCode.FILE_NOT_FOUND, file.toString());
    }
    DicomFileInfo info = DicomFiles.probe(file);
    if (!info.dicom()) {
      throw new KnifeException(ErrorCode.NOT_DICOM, file + "：" + info.notDicomReason());
    }
    BufferedImage frame = firstFrame(file);
    try {
      var out = new ByteArrayOutputStream();
      ImageIO.write(scale(frame, maxSize), "png", out);
      return out.toByteArray();
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法生成 PNG：" + e.getMessage(), e);
    }
  }

  private static BufferedImage firstFrame(Path file) {
    String ts = pixelTransferSyntax(file);
    if (TransferSyntaxType.forUID(ts) != TransferSyntaxType.NATIVE && !canDecode(ts)) {
      throw unsupported(ts);
    }
    ImageReader reader = dicomReader();
    try (ImageInputStream in = ImageIO.createImageInputStream(file.toFile())) {
      reader.setInput(in);
      DicomImageReadParam param = (DicomImageReadParam) reader.getDefaultReadParam();
      return reader.read(0, param);
    } catch (LinkageError e) {
      // ImageIO 可能已注册插件，但对应平台的 JNI 库不存在或不能加载。
      throw unsupported(ts);
    } catch (IOException | RuntimeException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法解码图像：" + e.getMessage(), e);
    } finally {
      reader.dispose();
    }
  }

  /** 读到像素数据为止，返回传输语法；没有像素数据时报 {@link ErrorCode#NO_PIXEL_DATA}。 */
  private static String pixelTransferSyntax(Path file) {
    try (DicomInputStream dis = new DicomInputStream(file.toFile())) {
      dis.readDatasetUntilPixelData();
      if (dis.tag() != Tag.PixelData && dis.tag() != Tag.FloatPixelData
          && dis.tag() != Tag.DoubleFloatPixelData) {
        throw new KnifeException(ErrorCode.NO_PIXEL_DATA, file.toString());
      }
      return dis.getTransferSyntax();
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法读取文件：" + e.getMessage(), e);
    }
  }

  private static boolean canDecode(String ts) {
    ImageReaderFactory.ImageReaderParam param = ImageReaderFactory.getImageReaderParam(ts);
    if (param == null) {
      return false;
    }
    try {
      ImageReaderFactory.getImageReader(param).dispose();
      return true;
    } catch (RuntimeException | LinkageError e) {
      return false;
    }
  }

  private static KnifeException unsupported(String ts) {
    return new KnifeException(ErrorCode.PREVIEW_UNSUPPORTED,
        UID.nameOf(ts) + "（" + ts + "）");
  }

  private static ImageReader dicomReader() {
    Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("DICOM");
    if (!readers.hasNext()) {
      throw new KnifeException(ErrorCode.INTERNAL_ERROR, "找不到 DICOM 图像解码器（dcm4che-imageio 未加载）");
    }
    return readers.next();
  }

  private static BufferedImage scale(BufferedImage src, int maxSize) {
    int w = src.getWidth();
    int h = src.getHeight();
    double ratio = Math.min(1.0, (double) maxSize / Math.max(w, h));
    int tw = Math.max(1, (int) Math.round(w * ratio));
    int th = Math.max(1, (int) Math.round(h * ratio));
    boolean gray = src.getColorModel().getNumComponents() == 1;
    var dst = new BufferedImage(tw, th, gray ? BufferedImage.TYPE_BYTE_GRAY : BufferedImage.TYPE_INT_RGB);
    Graphics2D g = dst.createGraphics();
    try {
      g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
      g.drawImage(src, 0, 0, tw, th, null);
    } finally {
      g.dispose();
    }
    return dst;
  }
}
