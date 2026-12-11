package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.cli.text.DiagnosisTextView;
import io.dcmknife.core.diag.AssociationReport.Endpoint;
import io.dcmknife.core.diag.ReportBuilder;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.pdu.AAbort;
import org.dcm4che3.net.pdu.AAssociateAC;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.junit.jupiter.api.Test;

class DiagnosisTextViewTest {
  private static ReportBuilder builder() {
    var rq = new AAssociateRQ();
    rq.setCallingAET("DCMKNIFE");
    rq.setCalledAET("PACS");
    rq.addPresentationContext(new PresentationContext(1, UID.CTImageStorage, UID.ExplicitVRLittleEndian));
    rq.addPresentationContext(new PresentationContext(3, UID.MRImageStorage, UID.ImplicitVRLittleEndian));
    return ReportBuilder.outbound(new Endpoint("DCMKNIFE", null, null), new Endpoint("PACS", "10.0.0.1", 104), rq);
  }

  private static String render(ReportBuilder b) {
    var bytes = new ByteArrayOutputStream();
    DiagnosisTextView.render(b.build(), new PrintStream(bytes, true, StandardCharsets.UTF_8));
    return bytes.toString(StandardCharsets.UTF_8);
  }

  @Test
  void rendersPartiesPcTableAndTimings() {
    var ac = new AAssociateAC();
    ac.addPresentationContext(new PresentationContext(1, 0, UID.ExplicitVRLittleEndian));
    ac.addPresentationContext(new PresentationContext(3, PresentationContext.ABSTRACT_SYNTAX_NOT_SUPPORTED,
        UID.ImplicitVRLittleEndian));
    var b = builder();
    b.connected();
    b.negotiated(ac);
    String text = render(b);
    assertThat(text).contains("DCMKNIFE", "PACS@10.0.0.1:104", "耗时");
    assertThat(text.lines().filter(l -> l.contains("不支持该 SOP 类"))).allMatch(l -> l.startsWith("  ×"));
    assertThat(text).doesNotContain("Wireshark");
  }

  @Test
  void showsReasonHintAndWiresharkOnlyForAbort() {
    var refused = builder();
    refused.failed(new ConnectException("Connection refused"));
    String t1 = render(refused);
    assertThat(t1).contains("CONNECTION_REFUSED", "建议").doesNotContain("Wireshark");

    var aborted = builder();
    aborted.connected();
    aborted.failed(new AAbort());
    assertThat(render(aborted)).contains("Wireshark", "tcp.port==104");
  }
}
