package io.dcmknife.core.image;

import io.dcmknife.core.dicom.BatchRewriter;
import io.dcmknife.core.dicom.DicomFileInfo;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomInputStream;

/**
 * 把 DICOM 文件无损压缩为 JPEG XL，写到新目录。每个文件压缩后立即解码核对，全部帧一致才写出；保留 SOP Instance UID。
 *
 * <p>没有像素数据、已是 JPEG XL 或可能有损的文件跳过；本机解码不了的传输语法，以及调色板、YBR、1 位、32 位等
 * 不能保证还原的像素格式记为失败。
 */
public final class TranscodeService {
  /** {@code --to} 目前唯一的取值。 */
  public static final String JXL_LOSSLESS = "jxl-lossless";

  private static final Set<String> JPEG_XL = Set.of(UID.JPEGXLLossless, UID.JPEGXLJPEGRecompression, UID.JPEGXL);

  /** 按定义一定无损的传输语法；其余（含 .81、.91 等可有损可无损的）都不作为来源。 */
  private static final Set<String> LOSSLESS = Set.of(
      UID.ImplicitVRLittleEndian, UID.ExplicitVRLittleEndian, UID.ExplicitVRBigEndian,
      UID.DeflatedExplicitVRLittleEndian, UID.RLELossless,
      UID.JPEGLossless, UID.JPEGLosslessSV1, UID.JPEGLSLossless, UID.JPEG2000Lossless,
      "1.2.840.10008.1.2.4.201", "1.2.840.10008.1.2.4.202"); // HTJ2K 无损

  private final LosslessCodec codec;

  public TranscodeService() {
    this(new JxlCodec());
  }

  TranscodeService(LosslessCodec codec) {
    this.codec = codec;
  }

  /** 校验目标格式、输入输出路径和编解码库；不合法时抛异常，不写任何文件。 */
  public void check(String to, List<Path> inputs, Path outputDir) {
    target(to, inputs, outputDir);
  }

  public BatchSummary run(String to, List<Path> inputs, Path outputDir, EventSink events, StopSignal stop) {
    return BatchRewriter.runFiles(target(to, inputs, outputDir), new Step(), events, stop);
  }

  private BatchRewriter.Target target(String to, List<Path> inputs, Path outputDir) {
    if (!JXL_LOSSLESS.equals(to)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "不支持的目标格式 " + to + "，可用：" + JXL_LOSSLESS);
    }
    if (outputDir == null) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请用 -o <目录> 指定输出目录");
    }
    var target = new BatchRewriter.Target(inputs, outputDir, false);
    BatchRewriter.validate(target);
    codec.checkAvailable();
    return target;
  }

  private final class Step implements BatchRewriter.FileStep {
    @Override
    public Optional<KnifeError> skipReason(Path file, DicomFileInfo info) throws IOException {
      try (DicomInputStream in = new DicomInputStream(file.toFile())) {
        Attributes header = in.readDatasetUntilPixelData();
        if (in.tag() != Tag.PixelData) {
          return Optional.of(ErrorCode.NO_PIXEL_DATA.toError(null));
        }
        String ts = in.getTransferSyntax();
        if (JPEG_XL.contains(ts)) {
          return Optional.of(ErrorCode.ALREADY_JPEG_XL.toError(null));
        }
        if (!LOSSLESS.contains(ts)) {
          return Optional.of(ErrorCode.SOURCE_NOT_LOSSLESS.toError(UID.nameOf(ts) + "（" + ts + "）"));
        }
        if (!codec.canDecode(ts)) {
          throw new KnifeException(ErrorCode.SOURCE_SYNTAX_UNSUPPORTED, UID.nameOf(ts) + "（" + ts + "）");
        }
        checkPixels(header);
        return Optional.empty();
      }
    }

    @Override
    public void write(Path file, OutputStream out) {
      try {
        codec.compress(file, out);
      } catch (IOException | RuntimeException e) {
        throw failed(e);
      }
    }

    @Override
    public void verify(Path file, Path written) {
      boolean same;
      try {
        codec.finish(written);
        same = codec.samePixels(file, written);
      } catch (IOException | RuntimeException e) {
        throw failed(e);
      }
      if (!same) {
        throw new KnifeException(ErrorCode.PIXEL_VERIFY_FAILED, null);
      }
    }

    /** 编解码库对不支持的图像常抛没有说明的 EOFException，不能当成磁盘读写错误。 */
    private static KnifeException failed(Exception e) {
      return new KnifeException(ErrorCode.TRANSCODE_FAILED,
          e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e);
    }
  }

  /** DICOM PS3.5 表 8.2.15-1 允许、且实测能逐位还原的组合。 */
  private static void checkPixels(Attributes ds) {
    String photometric = ds.getString(Tag.PhotometricInterpretation, "");
    int samples = ds.getInt(Tag.SamplesPerPixel, 1);
    int bits = ds.getInt(Tag.BitsAllocated, 0);
    boolean signed = ds.getInt(Tag.PixelRepresentation, 0) == 1;
    boolean layout = switch (photometric) {
      case "MONOCHROME1", "MONOCHROME2" -> samples == 1;
      case "RGB" -> samples == 3 && !signed;
      default -> false;
    };
    if (!layout || bits != 8 && bits != 16) {
      throw new KnifeException(ErrorCode.PIXEL_FORMAT_UNSUPPORTED,
          photometric + "，" + bits + " 位" + (signed ? "，有符号" : ""));
    }
  }
}
