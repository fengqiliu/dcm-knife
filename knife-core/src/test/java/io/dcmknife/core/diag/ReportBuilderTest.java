package io.dcmknife.core.diag;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.diag.AssociationReport.Endpoint;
import io.dcmknife.core.diag.AssociationReport.Outcome;
import java.net.ConnectException;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.pdu.AAssociateAC;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.junit.jupiter.api.Test;

class ReportBuilderTest {
  private static AAssociateRQ rq() {
    var rq = new AAssociateRQ();
    rq.setCallingAET("DCMKNIFE");
    rq.setCalledAET("PACS");
    rq.setMaxPDULength(16384);
    rq.addPresentationContext(new PresentationContext(1, UID.CTImageStorage,
        UID.ExplicitVRLittleEndian, UID.ImplicitVRLittleEndian));
    rq.addPresentationContext(new PresentationContext(3, UID.MRImageStorage, UID.ImplicitVRLittleEndian));
    return rq;
  }

  private static ReportBuilder builder() {
    return ReportBuilder.outbound(new Endpoint("DCMKNIFE", null, null), new Endpoint("PACS", "10.0.0.1", 104), rq());
  }

  @Test
  void reportMarksRejectedPcs() {
    var ac = new AAssociateAC();
    ac.setMaxPDULength(32768);
    ac.setImplClassUID("1.2.3");
    ac.setImplVersionName("PACS_1");
    ac.addPresentationContext(new PresentationContext(1, 0, UID.ExplicitVRLittleEndian));
    ac.addPresentationContext(new PresentationContext(3,
        PresentationContext.ABSTRACT_SYNTAX_NOT_SUPPORTED, UID.ImplicitVRLittleEndian));
    var b = builder();
    b.connected();
    b.negotiated(ac);
    b.operationDone();
    b.released();
    var r = b.build();

    assertThat(r.direction()).isEqualTo(AssociationReport.Direction.OUTBOUND);
    assertThat(r.outcome()).isEqualTo(Outcome.ESTABLISHED);
    assertThat(r.proposedMaxPdu()).isEqualTo(16384);
    assertThat(r.acceptedMaxPdu()).isEqualTo(32768);
    assertThat(r.remoteImplClassUid()).isEqualTo("1.2.3");
    assertThat(r.remoteImplVersionName()).isEqualTo("PACS_1");
    var rows = r.presentationContexts();
    assertThat(rows).hasSize(2);
    assertThat(rows.get(0).result()).isEqualTo("ACCEPTED");
    assertThat(rows.get(0).acceptedTs()).isEqualTo(UID.ExplicitVRLittleEndian);
    assertThat(rows.get(0).abstractSyntaxName()).isNotBlank();
    assertThat(rows.get(0).proposedTs()).containsExactly(UID.ExplicitVRLittleEndian, UID.ImplicitVRLittleEndian);
    assertThat(rows.get(1).result()).isEqualTo("ABSTRACT_SYNTAX_NOT_SUPPORTED");
    assertThat(rows.get(1).acceptedTs()).isNull();
    assertThat(rows.get(1).explanationZh()).contains("不支持该 SOP 类");
    assertThat(r.timings().connectMs()).isNotNull();
    assertThat(r.timings().negotiateMs()).isNotNull();
    assertThat(r.timings().operationMs()).isNotNull();
    assertThat(r.timings().releaseMs()).isNotNull();
    assertThat(r.error()).isNull();
  }

  @Test
  void rejectedAssociationMarksAllPcsNotNegotiated() {
    var b = builder();
    b.connected();
    b.failed(new AAssociateRJ(1, 1, AAssociateRJ.REASON_CALLED_AET_NOT_RECOGNIZED));
    var r = b.build();
    assertThat(r.outcome()).isEqualTo(Outcome.REJECTED);
    assertThat(r.error().code()).isEqualTo("ASSOC_REJECTED_CALLED_AE");
    assertThat(r.presentationContexts()).extracting(AssociationReport.PcRow::result)
        .containsOnly("NOT_NEGOTIATED");
  }

  @Test
  void connectFailureIsFailedWithoutConnectTiming() {
    var b = builder();
    b.failed(new ConnectException("Connection refused"));
    var r = b.build();
    assertThat(r.outcome()).isEqualTo(Outcome.FAILED);
    assertThat(r.error().code()).isEqualTo("CONNECTION_REFUSED");
    assertThat(r.timings().connectMs()).isNull();
    assertThat(r.timings().totalMs()).isGreaterThanOrEqualTo(0);
  }

  @Test
  void abortAfterNegotiationIsAborted() {
    var b = builder();
    b.connected();
    var ac = new AAssociateAC();
    ac.addPresentationContext(new PresentationContext(1, 0, UID.ExplicitVRLittleEndian));
    b.negotiated(ac);
    b.failed(new org.dcm4che3.net.pdu.AAbort());
    assertThat(b.build().outcome()).isEqualTo(Outcome.ABORTED);
  }
}
