package io.dcmknife.core.image;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ThumbnailServiceTest {
  @TempDir Path dir;

  private final ThumbnailService service = new ThumbnailService();

  @Test
  void rendersUncompressedFirstFrame() throws Exception {
    Path file = TestDicom.ct().write(dir.resolve("a.dcm"));

    BufferedImage img = read(service.png(file, 256));

    assertThat(img.getWidth()).isEqualTo(8);
    assertThat(img.getHeight()).isEqualTo(8);
  }

  @Test
  void scalesDownToMaxSize() throws Exception {
    TestDicom d = TestDicom.ct()
        .set(Tag.Rows, VR.US, "512").set(Tag.Columns, VR.US, "300")
        .set(Tag.WindowCenter, VR.DS, "40").set(Tag.WindowWidth, VR.DS, "400");
    d.attributes().setBytes(Tag.PixelData, VR.OW, new byte[512 * 300 * 2]);
    Path file = d.write(dir.resolve("big.dcm"));

    BufferedImage img = read(service.png(file, 256));

    assertThat(img.getWidth()).isEqualTo(150);
    assertThat(img.getHeight()).isEqualTo(256);
  }

  @Test
  void rendersBaselineJpeg() throws Exception {
    var gray = new BufferedImage(16, 16, BufferedImage.TYPE_BYTE_GRAY);
    var jpeg = new ByteArrayOutputStream();
    ImageIO.write(gray, "jpeg", jpeg);
    Attributes ds = TestDicom.ct().attributes();
    ds.setInt(Tag.Rows, VR.US, 16);
    ds.setInt(Tag.Columns, VR.US, 16);
    ds.setInt(Tag.BitsAllocated, VR.US, 8);
    ds.setInt(Tag.BitsStored, VR.US, 8);
    ds.setInt(Tag.HighBit, VR.US, 7);
    Path file = TestDicom.writeEncapsulated(dir.resolve("j.dcm"), ds, UID.JPEGBaseline8Bit, jpeg.toByteArray());

    BufferedImage img = read(service.png(file, 256));

    assertThat(img.getWidth()).isEqualTo(16);
    assertThat(img.getHeight()).isEqualTo(16);
  }

  @Test
  void rendersColorBaselineJpegWithCorrectColors() throws Exception {
    var red = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
    for (int y = 0; y < 16; y++) {
      for (int x = 0; x < 16; x++) {
        red.setRGB(x, y, 0xD02020);
      }
    }
    var jpeg = new ByteArrayOutputStream();
    ImageIO.write(red, "jpeg", jpeg);
    Attributes ds = TestDicom.ct().attributes();
    ds.setInt(Tag.Rows, VR.US, 16);
    ds.setInt(Tag.Columns, VR.US, 16);
    ds.setInt(Tag.SamplesPerPixel, VR.US, 3);
    ds.setString(Tag.PhotometricInterpretation, VR.CS, "YBR_FULL_422");
    ds.setInt(Tag.PlanarConfiguration, VR.US, 0);
    ds.setInt(Tag.BitsAllocated, VR.US, 8);
    ds.setInt(Tag.BitsStored, VR.US, 8);
    ds.setInt(Tag.HighBit, VR.US, 7);
    Path file = TestDicom.writeEncapsulated(dir.resolve("rgb.dcm"), ds, UID.JPEGBaseline8Bit, jpeg.toByteArray());

    int rgb = read(service.png(file, 256)).getRGB(8, 8);

    assertThat((rgb >> 16) & 0xFF).as("red").isGreaterThan(170);
    assertThat((rgb >> 8) & 0xFF).as("green").isLessThan(80);
    assertThat(rgb & 0xFF).as("blue").isLessThan(80);
  }

  @Test
  void jpeg2000IsUnsupported() {
    Path file = TestDicom.writeEncapsulated(dir.resolve("j2k.dcm"), TestDicom.ct().attributes(),
        UID.JPEG2000, new byte[] {(byte) 0xFF, 0x4F, (byte) 0xFF, 0x51});

    assertThatThrownBy(() -> service.png(file, 256))
        .isInstanceOfSatisfying(KnifeException.class, e -> {
          assertThat(e.code()).isEqualTo(ErrorCode.PREVIEW_UNSUPPORTED);
          assertThat(e.toError().message())
              .isEqualTo("此平台不支持该压缩格式预览：JPEG 2000 Image Compression（1.2.840.10008.1.2.4.91）");
        });
  }

  @Test
  void missingPixelDataIsReported() {
    Attributes ds = TestDicom.ct().attributes();
    ds.remove(Tag.PixelData);
    Path file = TestDicom.writeAttributes(dir.resolve("sr.dcm"), ds);

    assertThatThrownBy(() -> service.png(file, 256))
        .isInstanceOfSatisfying(KnifeException.class,
            e -> assertThat(e.code()).isEqualTo(ErrorCode.NO_PIXEL_DATA));
  }

  @Test
  void notDicomIsReported() throws Exception {
    Path file = Files.writeString(dir.resolve("a.txt"), "hello, not dicom at all");

    assertThatThrownBy(() -> service.png(file, 256))
        .isInstanceOfSatisfying(KnifeException.class,
            e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_DICOM));
  }

  @Test
  void rejectsOutOfRangeSize() {
    Path file = TestDicom.ct().write(dir.resolve("a.dcm"));

    assertThatThrownBy(() -> service.png(file, 16))
        .isInstanceOfSatisfying(KnifeException.class,
            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
  }

  private static BufferedImage read(byte[] png) throws Exception {
    BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
    assertThat(img).isNotNull();
    return img;
  }
}
