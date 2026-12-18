package io.dcmknife.core.net;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.pdu.RoleSelection;

/**
 * C-GET 时在同一关联上提议的存储 SOP 类。每个 SOP 类一个表示上下文，传输语法相同，并声明本端担任 SCP
 * （{@code RoleSelection(cuid, false, true)}），这样对方才能在关联上发 C-STORE。
 */
public final class StorageSopClasses {
  /** 一个关联最多 128 个表示上下文（pcid 1–255 的奇数）。 */
  public static final int MAX_PRESENTATION_CONTEXTS = 128;

  public static final List<String> DEFAULT = List.of(
      UID.CTImageStorage,
      UID.EnhancedCTImageStorage,
      UID.MRImageStorage,
      UID.EnhancedMRImageStorage,
      UID.ComputedRadiographyImageStorage,
      UID.DigitalXRayImageStorageForPresentation,
      UID.DigitalXRayImageStorageForProcessing,
      UID.DigitalMammographyXRayImageStorageForPresentation,
      UID.UltrasoundImageStorage,
      UID.UltrasoundMultiFrameImageStorage,
      UID.SecondaryCaptureImageStorage,
      UID.XRayAngiographicImageStorage,
      UID.XRayRadiofluoroscopicImageStorage,
      UID.NuclearMedicineImageStorage,
      UID.PositronEmissionTomographyImageStorage,
      UID.GrayscaleSoftcopyPresentationStateStorage,
      UID.BasicTextSRStorage,
      UID.EnhancedSRStorage,
      UID.ComprehensiveSRStorage,
      UID.KeyObjectSelectionDocumentStorage,
      UID.EncapsulatedPDFStorage,
      UID.VLPhotographicImageStorage);

  public static final List<String> TRANSFER_SYNTAXES = List.of(
      UID.ExplicitVRLittleEndian,
      UID.ImplicitVRLittleEndian,
      UID.JPEGBaseline8Bit,
      UID.JPEGLosslessSV1,
      UID.JPEG2000Lossless,
      UID.JPEG2000,
      UID.JPEGLSLossless,
      UID.RLELossless,
      UID.JPEGXLLossless);

  private StorageSopClasses() {}

  /** 默认列表加上额外的 SOP 类，去重并保持顺序。 */
  public static List<String> withExtra(List<String> extra) {
    var all = new LinkedHashSet<>(DEFAULT);
    if (extra != null) {
      all.addAll(extra);
    }
    return new ArrayList<>(all);
  }

  /** 把默认存储 SOP 类和 {@code extra} 加到关联请求里，表示上下文编号接在已有的后面。 */
  public static void addTo(AAssociateRQ rq, List<String> extra) {
    int pcid = rq.getNumberOfPresentationContexts() * 2 + 1;
    String[] tss = TRANSFER_SYNTAXES.toArray(String[]::new);
    for (String cuid : withExtra(extra)) {
      rq.addPresentationContext(new PresentationContext(pcid, cuid, tss));
      rq.addRoleSelection(new RoleSelection(cuid, false, true));
      pcid += 2;
    }
  }
}
