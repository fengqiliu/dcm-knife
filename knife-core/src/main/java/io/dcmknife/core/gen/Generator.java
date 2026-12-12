package io.dcmknife.core.gen;

import io.dcmknife.core.dicom.DicomFiles;
import io.dcmknife.core.dicom.FileWriteSupport;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomOutputStream;
import org.dcm4che3.util.UIDUtils;

/** 生成用于联调的 DICOM。文件模板保留像素、私有属性及引用，不提供脱敏保证。 */
public final class Generator {
  private static final Map<String, String> CLASSES = Map.of(
      "CT", UID.CTImageStorage, "MR", UID.MRImageStorage, "CR", UID.ComputedRadiographyImageStorage,
      "DX", UID.DigitalXRayImageStorageForPresentation, "US", UID.UltrasoundImageStorage);

  public record Request(String template, Path output, int studies, int series, int instances,
      String patientId, String patientName) {
    public Request {
      if (template == null || template.isBlank() || output == null) throw invalid("请指定模板和输出目录");
      if (studies < 1 || series < 1 || instances < 1 || studies > 100000 || series > 100000 || instances > 100000
          || (long) studies * series * instances > 100000) {
        throw invalid("各级数量须为正整数，总数不得超过 100000");
      }
      patientId = pattern(patientId, "TEST{n}", studies);
      patientName = pattern(patientName, "TEST^{n}", studies);
      if (template.startsWith("builtin:")) {
        if (!CLASSES.containsKey(template.substring(8).toUpperCase(Locale.ROOT))) {
          throw invalid("内置模板支持 CT、MR、CR、DX、US");
        }
      } else {
        try {
          if (!Files.isRegularFile(Path.of(template))) throw new KnifeException(ErrorCode.FILE_NOT_FOUND, template);
        } catch (InvalidPathException e) {
          throw invalid("模板文件路径无效");
        }
      }
      if (Files.exists(output) && !Files.isDirectory(output)) throw invalid("输出位置必须为目录");
    }

    public int total() {
      return studies * series * instances;
    }
  }

  private static String pattern(String value, String fallback, int studies) {
    if (value == null || value.isBlank()) return fallback;
    if (value.contains("\\") || value.chars().anyMatch(Character::isISOControl)
        || value.replace("{n}", String.valueOf(studies)).length() > 64) {
      throw invalid("患者 ID 和姓名展开后应在 64 字符内，不能包含反斜杠或控制字符");
    }
    return value.strip();
  }

  private static KnifeException invalid(String message) {
    return new KnifeException(ErrorCode.INVALID_ARGUMENT, message);
  }

  private record Template(Attributes data, String syntax) {}

  private static Template load(String template) {
    if (template.startsWith("builtin:")) {
      String modality = template.substring(8).toUpperCase(Locale.ROOT);
      return new Template(synthetic(modality), UID.ExplicitVRLittleEndian);
    }
    Path file = Path.of(template);
    var info = DicomFiles.probe(file);
    if (!info.dicom() || info.dicomdir()) throw new KnifeException(ErrorCode.NOT_DICOM, "请提供 DICOM 实例模板");
    try (var in = new DicomInputStream(file.toFile())) {
      in.readFileMetaInformation();
      Attributes data = in.readDataset();
      if (!data.containsValue(Tag.SOPClassUID)) throw invalid("模板缺少 SOP Class UID");
      data.setSpecificCharacterSet("ISO_IR 192");
      return new Template(data, in.getTransferSyntax());
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "读取模板失败：" + file, e);
    }
  }

  private static Attributes synthetic(String modality) {
    var ds = new Attributes();
    ds.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    ds.setString(Tag.SOPClassUID, VR.UI, CLASSES.get(modality));
    ds.setString(Tag.Modality, VR.CS, modality);
    ds.setString(Tag.ImageType, VR.CS, "DERIVED", "SECONDARY");
    ds.setString(Tag.StudyDate, VR.DA, LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE));
    ds.setString(Tag.StudyDescription, VR.LO, "SYNTHETIC TEST ONLY");
    ds.setString(Tag.BurnedInAnnotation, VR.CS, "NO");
    ds.setString(Tag.PhotometricInterpretation, VR.CS, "MONOCHROME2");
    ds.setInt(Tag.SamplesPerPixel, VR.US, 1);
    int size = 64;
    ds.setInt(Tag.Rows, VR.US, size);
    ds.setInt(Tag.Columns, VR.US, size);
    ds.setInt(Tag.BitsAllocated, VR.US, 16);
    ds.setInt(Tag.BitsStored, VR.US, 12);
    ds.setInt(Tag.HighBit, VR.US, 11);
    ds.setInt(Tag.PixelRepresentation, VR.US, 0);
    byte[] pixels = new byte[size * size * 2];
    for (int y = 0; y < size; y++) {
      for (int x = 0; x < size; x++) {
        int value = (x - 32) * (x - 32) + (y - 32) * (y - 32) < 256 ? 4095 : x * 48 + y * 8;
        int pos = (y * size + x) * 2;
        pixels[pos] = (byte) value;
        pixels[pos + 1] = (byte) (value >> 8);
      }
    }
    ds.setBytes(Tag.PixelData, VR.OW, pixels);
    return ds;
  }

  public BatchSummary run(Request req, EventSink events, StopSignal stop) {
    var template = load(req.template());
    var counts = new BatchSummary.Collector();
    var data = template.data();
    for (int study = 1; study <= req.studies() && !stop.stopped(); study++) {
      String n = String.valueOf(study);
      data.setString(Tag.PatientID, VR.LO, req.patientId().replace("{n}", n));
      data.setString(Tag.PatientName, VR.PN, req.patientName().replace("{n}", n));
      data.setString(Tag.StudyInstanceUID, VR.UI, UIDUtils.createUID());
      data.setString(Tag.StudyID, VR.SH, n);
      data.setString(Tag.AccessionNumber, VR.SH, "TEST" + n);
      String frame = UIDUtils.createUID();
      for (int series = 1; series <= req.series() && !stop.stopped(); series++) {
        data.setString(Tag.SeriesInstanceUID, VR.UI, UIDUtils.createUID());
        data.setInt(Tag.SeriesNumber, VR.IS, series);
        if (data.contains(Tag.FrameOfReferenceUID) || req.template().startsWith("builtin:")) {
          data.setString(Tag.FrameOfReferenceUID, VR.UI, frame);
        }
        for (int i = 1; i <= req.instances() && !stop.stopped(); i++) {
          String uid = UIDUtils.createUID();
          data.setString(Tag.SOPInstanceUID, VR.UI, uid);
          data.setInt(Tag.InstanceNumber, VR.IS, i);
          Path path = req.output().resolve(uid + ".dcm");
          try {
            FileWriteSupport.writeAtomically(path, out -> {
              var dos = new DicomOutputStream(out, UID.ExplicitVRLittleEndian);
              dos.writeDataset(data.createFileMetaInformation(template.syntax()), data);
              dos.finish();
            });
            counts.succeeded();
            events.emit(KnifeEvent.of("file_done", Map.of("path", req.template(), "output", path.toString())));
          } catch (IOException e) {
            String message = "写入测试文件失败：" + e.getMessage();
            counts.failed(new BatchSummary.FileFailure(path.toString(), "IO_ERROR", message));
            events.emit(KnifeEvent.of("file_error", Map.of("path", path.toString(), "code", "IO_ERROR",
                "message", message)));
          }
          if (counts.done() % 100 == 0) progress(req, counts, events);
        }
      }
    }
    if (counts.done() == 0 || counts.done() % 100 != 0) progress(req, counts, events);
    return counts.build();
  }

  private static void progress(Request req, BatchSummary.Collector counts, EventSink events) {
    events.emit(KnifeEvent.of("progress", Map.of("done", counts.done(), "total", req.total(),
        "failed", counts.failedCount())));
  }
}
