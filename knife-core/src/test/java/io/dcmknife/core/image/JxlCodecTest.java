package io.dcmknife.core.image;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 不需要原生库的部分：缺库时的报错、像素比对和颜色标记修正。 */
class JxlCodecTest {
  @TempDir Path dir;

  private final JxlCodec codec = new JxlCodec();

  @Test
  void reportsMissingLibraryEveryTime() {
    for (int i = 0; i < 2; i++) {
      assertThatThrownBy(() -> new JxlCodec().checkAvailable()).isInstanceOfSatisfying(KnifeException.class,
          e -> assertThat(e.code()).isEqualTo(ErrorCode.CODEC_UNAVAILABLE));
    }
  }

  /** RLE 解码器不在发行包中；Deflated 文件无法随机访问，核对时读不出像素。 */
  @Test
  void knowsWhichSourcesCannotBeDecoded() {
    assertThat(codec.canDecode(UID.ExplicitVRLittleEndian)).isTrue();
    assertThat(codec.canDecode(UID.ImplicitVRLittleEndian)).isTrue();
    assertThat(codec.canDecode(UID.ExplicitVRBigEndian)).isTrue();
    assertThat(codec.canDecode(UID.RLELossless)).isFalse();
    assertThat(codec.canDecode(UID.DeflatedExplicitVRLittleEndian)).isFalse();
    assertThat(codec.canDecode("1.2.840.10008.1.2.4.201")).isFalse();
  }

  @Test
  void samePixelsComparesEveryFrame() throws IOException {
    byte[] pixels = new byte[8 * 8 * 2 * 2];
    Path a = gray("a.dcm", pixels, 2);
    assertThat(codec.samePixels(a, gray("same.dcm", pixels, 2))).isTrue();
    assertThat(codec.samePixels(a, gray("fewer.dcm", new byte[8 * 8 * 2], 1))).isFalse();
    pixels[pixels.length - 2] = 1;
    assertThat(codec.samePixels(a, gray("last-frame.dcm", pixels, 2))).isFalse();
  }

  @Test
  void samePixelsSeesUnusedHighBits() throws IOException {
    byte[] pixels = new byte[8 * 8 * 2];
    Path a = gray("a.dcm", pixels, 1);
    pixels[1] = (byte) 0x80;
    assertThat(codec.samePixels(a, gray("b.dcm", pixels, 1))).isFalse();
  }

  @Test
  void samePixelsIgnoresPlanarLayout() throws IOException {
    byte[] interleaved = new byte[8 * 8 * 3];
    byte[] planar = new byte[8 * 8 * 3];
    for (int i = 0; i < 64; i++) {
      for (int c = 0; c < 3; c++) {
        interleaved[i * 3 + c] = planar[c * 64 + i] = (byte) (i * 3 + c * 50);
      }
    }
    assertThat(codec.samePixels(rgb("i.dcm", interleaved, 0), rgb("p.dcm", planar, 1))).isTrue();
    assertThat(codec.samePixels(rgb("i.dcm", interleaved, 0), rgb("wrong.dcm", planar, 0))).isFalse();
  }

  @Test
  void fixesOnlyTopLevelColourLabel() throws IOException {
    TestDicom d = TestDicom.ct().set(Tag.PhotometricInterpretation, VR.CS, "XYB");
    var icon = new Attributes();
    icon.setString(Tag.PhotometricInterpretation, VR.CS, "XYB");
    d.attributes().newSequence(Tag.IconImageSequence, 1).add(icon);
    // 位于 (0028,0004) 之前的序列，也不能误改
    var ref = new Attributes();
    ref.setString(Tag.PhotometricInterpretation, VR.CS, "XYB");
    d.attributes().newSequence(Tag.ReferencedImageSequence, 1).add(ref);
    Path file = d.write(dir.resolve("a.dcm"));
    long size = Files.size(file);

    JxlCodec.labelRgb(file);

    Attributes ds = TestDicom.read(file);
    assertThat(ds.getString(Tag.PhotometricInterpretation)).isEqualTo("RGB");
    assertThat(ds.getNestedDataset(Tag.IconImageSequence).getString(Tag.PhotometricInterpretation)).isEqualTo("XYB");
    assertThat(ds.getNestedDataset(Tag.ReferencedImageSequence).getString(Tag.PhotometricInterpretation))
        .isEqualTo("XYB");
    assertThat(Files.size(file)).isEqualTo(size);
  }

  @Test
  void leavesOtherColourLabelsAlone() throws IOException {
    Path file = TestDicom.ct().write(dir.resolve("a.dcm"));
    byte[] before = Files.readAllBytes(file);
    JxlCodec.labelRgb(file);
    assertThat(Files.readAllBytes(file)).isEqualTo(before);
  }

  private Path gray(String name, byte[] pixels, int frames) {
    TestDicom d = TestDicom.ct().set(Tag.NumberOfFrames, VR.IS, String.valueOf(frames));
    d.attributes().setBytes(Tag.PixelData, VR.OW, pixels.clone());
    return d.write(dir.resolve(name));
  }

  private Path rgb(String name, byte[] pixels, int planar) {
    TestDicom d = TestDicom.ct().set(Tag.PhotometricInterpretation, VR.CS, "RGB");
    Attributes ds = d.attributes();
    ds.setInt(Tag.SamplesPerPixel, VR.US, 3);
    ds.setInt(Tag.PlanarConfiguration, VR.US, planar);
    ds.setInt(Tag.BitsAllocated, VR.US, 8);
    ds.setInt(Tag.BitsStored, VR.US, 8);
    ds.setInt(Tag.HighBit, VR.US, 7);
    ds.setBytes(Tag.PixelData, VR.OB, pixels.clone());
    return d.write(dir.resolve(name));
  }
}
