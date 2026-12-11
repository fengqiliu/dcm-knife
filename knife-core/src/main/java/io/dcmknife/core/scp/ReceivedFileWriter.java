package io.dcmknife.core.scp;

import io.dcmknife.core.dicom.FileWriteSupport;
import io.dcmknife.core.dicom.PathNames;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.io.DicomOutputStream;

/** 把收到的影像写到 {@code <root>/<PatientID>/<StudyUID>/<SeriesUID>/<SOPUID>.dcm}，先写 .part 再改名。 */
public final class ReceivedFileWriter {
  public static final String NO_PATIENT_ID = "_NO_PATIENT_ID_";

  private final Path root;

  public ReceivedFileWriter(Path root) {
    this.root = root;
  }

  /** @param duplicate 目标文件已存在（同一 SOP 实例再次收到），旧文件已被替换 */
  public record Written(Path path, boolean duplicate) {}

  public Written write(Attributes fmi, Attributes ds, String patientId, String studyUid, String seriesUid,
      String sopUid) throws IOException {
    String patient = patientId == null || patientId.isBlank() ? NO_PATIENT_ID : patientId;
    Path target = root.resolve(PathNames.safeSegment(patient))
        .resolve(PathNames.safeSegment(studyUid))
        .resolve(PathNames.safeSegment(seriesUid))
        .resolve(PathNames.safeSegment(sopUid) + ".dcm");
    boolean duplicate = Files.exists(target);
    FileWriteSupport.writeAtomically(target, out -> {
      var dos = new DicomOutputStream(out, org.dcm4che3.data.UID.ExplicitVRLittleEndian);
      dos.writeDataset(fmi, ds);
      dos.finish();
    });
    return new Written(target, duplicate);
  }
}
