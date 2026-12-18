package io.dcmknife.core.image;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 批处理规则的测试；编解码库不在测试类路径上，用假的 {@link LosslessCodec}，真实编解码由发行包冒烟测试覆盖。 */
class TranscodeServiceTest {
  private static final String TS = "1.2.840.10008.1.2.4.";

  @TempDir Path dir;

  private final FakeCodec codec = new FakeCodec();
  private final List<KnifeEvent> events = new ArrayList<>();

  /** 压缩即复制文件。 */
  private static final class FakeCodec implements LosslessCodec {
    boolean available = true;
    boolean same = true;
    String undecodable;
    IOException failure;
    Path finished;

    @Override
    public void checkAvailable() {
      if (!available) {
        throw new KnifeException(ErrorCode.CODEC_UNAVAILABLE, null);
      }
    }

    @Override
    public boolean canDecode(String tsuid) {
      return !tsuid.equals(undecodable);
    }

    @Override
    public void compress(Path source, OutputStream out) throws IOException {
      if (failure != null) {
        throw failure;
      }
      Files.copy(source, out);
    }

    @Override
    public void finish(Path compressed) {
      finished = compressed;
    }

    @Override
    public boolean samePixels(Path source, Path compressed) {
      assertThat(finished).as("先收尾再核对").isEqualTo(compressed);
      return same;
    }
  }

  private BatchSummary run() {
    return new TranscodeService(codec).run(TranscodeService.JXL_LOSSLESS, List.of(dir.resolve("in")),
        dir.resolve("out"), events::add, StopSignal.NEVER);
  }

  private void encapsulated(String tsuid) {
    TestDicom.writeEncapsulated(dir.resolve("in/a.dcm"), TestDicom.ct().attributes(), tsuid, new byte[] {1, 2});
  }

  private static void assertSkipped(BatchSummary s, ErrorCode code) {
    assertThat(s.skipped()).isEqualTo(1);
    assertThat(s.failed()).isZero();
    assertThat(s.failures()).singleElement().satisfies(f -> assertThat(f.code()).isEqualTo(code.name()));
  }

  private static void assertFailed(BatchSummary s, ErrorCode code) {
    assertThat(s.failed()).isEqualTo(1);
    assertThat(s.failures()).singleElement().satisfies(f -> assertThat(f.code()).isEqualTo(code.name()));
  }

  @Test
  void skipsFileWithoutPixelData() {
    TestDicom d = TestDicom.ct();
    d.attributes().remove(Tag.PixelData);
    d.write(dir.resolve("in/a.dcm"));
    assertSkipped(run(), ErrorCode.NO_PIXEL_DATA);
  }

  @ParameterizedTest
  @ValueSource(strings = {"110", "111", "112"})
  void skipsJpegXl(String suffix) {
    encapsulated(TS + suffix);
    assertSkipped(run(), ErrorCode.ALREADY_JPEG_XL);
  }

  @ParameterizedTest
  @ValueSource(strings = {"50", "51", "81", "91", "203"})
  void skipsPossiblyLossySources(String suffix) {
    encapsulated(TS + suffix);
    BatchSummary s = run();
    assertSkipped(s, ErrorCode.SOURCE_NOT_LOSSLESS);
    assertThat(s.failures().getFirst().message()).contains(TS + suffix);
  }

  @ParameterizedTest
  @ValueSource(strings = {TS + "57", TS + "70", TS + "80", TS + "90", UID.RLELossless})
  void acceptsLosslessCompressedSources(String tsuid) {
    encapsulated(tsuid);
    assertThat(run().succeeded()).isEqualTo(1);
    assertThat(dir.resolve("out/a.dcm")).exists();
  }

  @ParameterizedTest
  @ValueSource(strings = {UID.ImplicitVRLittleEndian, UID.ExplicitVRLittleEndian, UID.ExplicitVRBigEndian})
  void acceptsUncompressedSources(String tsuid) throws IOException {
    Attributes ds = TestDicom.ct().attributes();
    Files.createDirectories(dir.resolve("in"));
    try (var out = new DicomOutputStream(dir.resolve("in/a.dcm").toFile())) {
      out.writeDataset(ds.createFileMetaInformation(tsuid), ds);
    }
    assertThat(run().succeeded()).isEqualTo(1);
  }

  @Test
  void uncompressedButOnceLossyIsAccepted() {
    TestDicom.ct().set(Tag.LossyImageCompression, VR.CS, "01").write(dir.resolve("in/a.dcm"));
    assertThat(run().succeeded()).isEqualTo(1);
  }

  @ParameterizedTest
  @CsvSource({
      "PALETTE COLOR, 1, 8, 0", "YBR_FULL, 3, 8, 0", "YBR_FULL_422, 3, 8, 0",
      "MONOCHROME2, 1, 1, 0", "MONOCHROME2, 1, 32, 0", "RGB, 3, 8, 1"})
  void rejectsUnsupportedPixels(String photometric, int samples, int bits, int signed) {
    TestDicom d = pixels(photometric, samples, bits, signed);
    d.write(dir.resolve("in/a.dcm"));
    assertFailed(run(), ErrorCode.PIXEL_FORMAT_UNSUPPORTED);
    assertThat(dir.resolve("out/a.dcm")).doesNotExist();
  }

  @ParameterizedTest
  @CsvSource({"MONOCHROME1, 1, 8, 1", "MONOCHROME2, 1, 16, 1", "RGB, 3, 8, 0", "RGB, 3, 16, 0"})
  void acceptsSupportedPixels(String photometric, int samples, int bits, int signed) {
    pixels(photometric, samples, bits, signed).write(dir.resolve("in/a.dcm"));
    assertThat(run().succeeded()).isEqualTo(1);
  }

  private static TestDicom pixels(String photometric, int samples, int bits, int signed) {
    TestDicom d = TestDicom.ct().set(Tag.PhotometricInterpretation, VR.CS, photometric);
    d.attributes().setInt(Tag.SamplesPerPixel, VR.US, samples);
    d.attributes().setInt(Tag.BitsAllocated, VR.US, bits);
    d.attributes().setInt(Tag.PixelRepresentation, VR.US, signed);
    return d;
  }

  @Test
  void undecodableSourceFailsWithClearReason() {
    encapsulated(UID.RLELossless);
    codec.undecodable = UID.RLELossless;
    BatchSummary s = run();
    assertFailed(s, ErrorCode.SOURCE_SYNTAX_UNSUPPORTED);
    assertThat(s.failures().getFirst().message()).contains(UID.RLELossless);
  }

  /** 解码器对个别文件抛出的 EOFException 等，不能报成磁盘读写错误。 */
  @Test
  void codecFailureIsNotReportedAsDiskError() {
    TestDicom.ct().write(dir.resolve("in/a.dcm"));
    codec.failure = new java.io.EOFException();
    assertFailed(run(), ErrorCode.TRANSCODE_FAILED);
    assertThat(dir.resolve("out/a.dcm")).doesNotExist();
  }

  /** 含患者信息的中间文件只能在用户选择的输出目录中，中断后才找得到。 */
  @Test
  void intermediateFileStaysInOutputDirectory() {
    TestDicom.ct().write(dir.resolve("in/a.dcm"));
    run();
    assertThat(codec.finished.getParent()).isEqualTo(dir.resolve("out"));
  }

  @Test
  void mismatchFailsWithoutOutput() {
    TestDicom.ct().write(dir.resolve("in/a.dcm"));
    codec.same = false;
    assertFailed(run(), ErrorCode.PIXEL_VERIFY_FAILED);
    assertThat(dir.resolve("out/a.dcm")).doesNotExist();
  }

  @Test
  void missingCodecFailsBeforeAnyFile() {
    TestDicom.ct().write(dir.resolve("in/a.dcm"));
    codec.available = false;
    assertThatThrownBy(this::run).isInstanceOfSatisfying(KnifeException.class,
        e -> assertThat(e.code()).isEqualTo(ErrorCode.CODEC_UNAVAILABLE));
    assertThat(events).isEmpty();
    assertThat(dir.resolve("out")).doesNotExist();
  }

  @Test
  void rejectsUnknownTargetAndMissingOutput() {
    TestDicom.ct().write(dir.resolve("in/a.dcm"));
    var service = new TranscodeService(codec);
    var inputs = List.of(dir.resolve("in"));
    assertThatThrownBy(() -> service.check("jxl", inputs, dir.resolve("out")))
        .hasMessageContaining(TranscodeService.JXL_LOSSLESS)
        .isInstanceOfSatisfying(KnifeException.class,
            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
    assertThatThrownBy(() -> service.check(TranscodeService.JXL_LOSSLESS, inputs, null))
        .isInstanceOfSatisfying(KnifeException.class,
            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
  }
}
