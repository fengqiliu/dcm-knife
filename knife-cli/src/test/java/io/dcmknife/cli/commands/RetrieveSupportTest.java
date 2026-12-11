package io.dcmknife.cli.commands;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.cli.commands.RetrieveSupport.RetrieveView;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.scu.RetrieveService.RetrieveResult;
import java.util.List;
import org.junit.jupiter.api.Test;

class RetrieveSupportTest {
  private static RetrieveResult result(int completed, int failed, int warning, int status, boolean error) {
    var s = StatusExplainer.explain(status);
    var err = error ? ErrorCode.DIMSE_FAILURE.toError("状态 " + s.hex()) : null;
    return new RetrieveResult(completed, failed, warning, 0, s, List.of(), List.of(), null, err);
  }

  private static String code(RetrieveResult r) {
    var view = new RetrieveView("get", "STUDY", null, "out", r.completed(), r.failed(), r.warning(), r.remaining(),
        r.finalStatus(), r.failedSopInstanceUids(), r.storedFiles());
    var cr = RetrieveSupport.toResult("get", r, view, "hint");
    return cr.ok() ? "OK" : cr.error().code();
  }

  @Test
  void partialSubOperationFailureStatusesWithCompletedAreDowngraded() {
    assertThat(code(result(1, 1, 0, 0xA702, true))).isEqualTo("PARTIAL_FAILURE");
    assertThat(code(result(0, 1, 1, 0xA702, true))).isEqualTo("PARTIAL_FAILURE");
    assertThat(code(result(1, 1, 0, 0xB000, false))).isEqualTo("PARTIAL_FAILURE");
  }

  @Test
  void otherFailureStatusesStayDimseFailureEvenWithCompletedSubOperations() {
    assertThat(code(result(2, 1, 0, 0xC000, true))).isEqualTo("DIMSE_FAILURE");
    assertThat(code(result(2, 1, 0, 0xA801, true))).isEqualTo("DIMSE_FAILURE");
    assertThat(code(result(2, 1, 0, 0xA700, true))).isEqualTo("DIMSE_FAILURE");
  }

  @Test
  void totalFailureOrNothingCompletedStaysDimseFailure() {
    assertThat(code(result(0, 3, 0, 0xA702, true))).isEqualTo("DIMSE_FAILURE");
    assertThat(code(result(2, 0, 0, 0xA702, true))).isEqualTo("DIMSE_FAILURE");
  }

  @Test
  void successWithoutFailures() {
    assertThat(code(result(3, 0, 0, 0x0000, false))).isEqualTo("OK");
  }
}
