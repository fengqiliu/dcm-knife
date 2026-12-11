package io.dcmknife.core.diag;

import static org.assertj.core.api.Assertions.assertThat;

import org.dcm4che3.net.pdu.AAssociateRJ;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

class RejectExplainerTest {
  @Test
  void calledAeRejected() {
    var e = RejectExplainer.explain(new AAssociateRJ(1, 1, AAssociateRJ.REASON_CALLED_AET_NOT_RECOGNIZED));
    assertThat(e.code()).isEqualTo("ASSOC_REJECTED_CALLED_AE");
    assertThat(e.hint()).contains("AE Title");
    assertThat(e.message()).contains("永久");
  }

  @ParameterizedTest
  @CsvSource({
      "1,1,1,ASSOC_REJECTED_NO_REASON",
      "1,1,2,ASSOC_REJECTED_APP_CONTEXT",
      "1,1,3,ASSOC_REJECTED_CALLING_AE",
      "1,1,7,ASSOC_REJECTED_CALLED_AE",
      "1,2,1,ASSOC_REJECTED_NO_REASON",
      "1,2,2,ASSOC_REJECTED_PROTOCOL_VERSION",
      "2,3,1,ASSOC_REJECTED_CONGESTION",
      "2,3,2,ASSOC_REJECTED_LOCAL_LIMIT",
      "2,1,9,ASSOC_REJECTED_NO_REASON"})
  void mapsSourceAndReason(int result, int source, int reason, String code) {
    var e = RejectExplainer.explain(new AAssociateRJ(result, source, reason));
    assertThat(e.code()).isEqualTo(code);
    assertThat(e.message()).contains(result == 1 ? "永久" : "临时");
  }
}
