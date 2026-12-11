package io.dcmknife.core.diag;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.result.ErrorCode;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import org.dcm4che3.net.pdu.AAbort;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.junit.jupiter.api.Test;

class ErrorClassifierTest {
  private static String code(Throwable t) {
    return ErrorClassifier.classify(t).code();
  }

  @Test
  void connectRefused() {
    assertThat(code(new ConnectException("Connection refused"))).isEqualTo("CONNECTION_REFUSED");
  }

  @Test
  void peerReset() {
    assertThat(code(new SocketException("Connection reset"))).isEqualTo("PEER_CLOSED");
    assertThat(code(new EOFException())).isEqualTo("PEER_CLOSED");
  }

  @Test
  void networkErrors() {
    assertThat(code(new UnknownHostException("pacs.local"))).isEqualTo("UNKNOWN_HOST");
    assertThat(code(new NoRouteToHostException("No route"))).isEqualTo("HOST_UNREACHABLE");
    assertThat(code(new SocketTimeoutException("Connect timed out"))).isEqualTo("CONNECT_TIMEOUT");
    assertThat(code(new IOException("Timeout for receiving A-ASSOCIATE-AC")))
        .isEqualTo("ASSOCIATE_TIMEOUT");
    assertThat(code(new SocketTimeoutException("Timeout for receiving response")))
        .isEqualTo("RESPONSE_TIMEOUT");
  }

  @Test
  void dicomErrors() {
    assertThat(code(new AAssociateRJ(1, 1, 7))).isEqualTo("ASSOC_REJECTED_CALLED_AE");
    var abort = ErrorClassifier.classify(new AAbort(2, 0));
    assertThat(abort.code()).isEqualTo("ASSOC_ABORTED");
    assertThat(abort.message()).contains("服务提供方");
  }

  @Test
  void unwrapsCauseAndFallsBackToInternalError() {
    assertThat(code(new IOException("wrap", new ConnectException("refused")))).isEqualTo("CONNECTION_REFUSED");
    var other = ErrorClassifier.classify(new IllegalStateException("x"));
    assertThat(other.code()).isEqualTo("INTERNAL_ERROR");
    assertThat(other.message()).contains("IllegalStateException");
  }

  @Test
  void everyErrorCodeHasChineseMessageAndHint() {
    for (ErrorCode c : ErrorCode.values()) {
      assertThat(c.message()).as(c.name()).matches("(?s).*\\p{IsHan}.*");
      assertThat(c.hint()).as(c.name()).isNotBlank();
    }
  }
}
