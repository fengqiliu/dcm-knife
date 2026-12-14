package io.dcmknife.core.stgcmt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.IntStream;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;

class CommitReportTest {
  private static final CommitItem FIRST = new CommitItem(UID.CTImageStorage, "2.25.1");
  private static final CommitItem SECOND = new CommitItem(UID.CTImageStorage, "2.25.2");
  private static final String TX = "2.25.3";

  private static Attributes command(int type) {
    var cmd = new Attributes();
    cmd.setString(Tag.AffectedSOPClassUID, VR.UI, UID.StorageCommitmentPushModel);
    cmd.setString(Tag.AffectedSOPInstanceUID, VR.UI, UID.StorageCommitmentPushModelInstance);
    cmd.setInt(Tag.EventTypeID, VR.US, type);
    return cmd;
  }

  private static Attributes success(CommitItem... items) {
    return CommitService.eventInfo(TX, new CommitOutcome(List.of(items), List.of()));
  }

  @Test
  void verifiesTransactionObjectAndEventType() {
    var items = List.of(FIRST);
    var info = success(FIRST);
    assertThatThrownBy(() -> CommitReport.parse("2.25.4", items, command(1), info))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Transaction UID");
    assertThatThrownBy(() -> CommitReport.parse(TX, items, command(2), info))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Event Type");
    var wrong = command(1);
    wrong.setString(Tag.AffectedSOPInstanceUID, VR.UI, "2.25.5");
    assertThatThrownBy(() -> CommitReport.parse(TX, items, wrong, info))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SOP");
  }

  @Test
  void requiresExactCoverageRegardlessOfOrder() {
    var items = List.of(FIRST, SECOND);
    assertThat(CommitReport.parse(TX, items, command(1), success(SECOND, FIRST)).succeeded()).isEqualTo(2);
    for (var info : List.of(success(FIRST), success(FIRST, FIRST), success(FIRST, SECOND, FIRST),
        success(FIRST, new CommitItem(UID.MRImageStorage, SECOND.sopInstanceUid())),
        success(FIRST, new CommitItem(UID.CTImageStorage, "2.25.99")))) {
      assertThatThrownBy(() -> CommitReport.parse(TX, items, command(1), info))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void failureNeedsReasonAndCannotAlsoBeSuccessful() {
    var failure = new CommitFailure(FIRST.sopInstanceUid(), FIRST.sopClassUid(), 0x0112, "");
    var info = CommitService.eventInfo(TX, new CommitOutcome(List.of(FIRST), List.of(failure)));
    assertThatThrownBy(() -> CommitReport.parse(TX, List.of(FIRST), command(2), info))
        .isInstanceOf(IllegalArgumentException.class);
    info.remove(Tag.ReferencedSOPSequence);
    assertThatThrownBy(() -> CommitReport.parse(TX, List.of(FIRST), command(1), info))
        .isInstanceOf(IllegalArgumentException.class);
    info.getSequence(Tag.FailedSOPSequence).getFirst().remove(Tag.FailureReason);
    assertThatThrownBy(() -> CommitReport.parse(TX, List.of(FIRST), command(2), info))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Reason");
  }

  @Test
  void allFailuresAreCountedEvenBeyondDetailLimit() {
    var items = IntStream.range(1, 1003).mapToObj(i -> new CommitItem(UID.CTImageStorage, "2.25." + i)).toList();
    var failures = items.stream().map(i -> new CommitFailure(i.sopInstanceUid(), i.sopClassUid(), 0x0110, "")).toList();
    var info = CommitService.eventInfo(TX, new CommitOutcome(List.of(), failures));
    var report = CommitReport.parse(TX, items, command(2), info);
    assertThat(report.succeeded()).isZero();
    assertThat(report.failed()).isEqualTo(items.size());
    assertThat(report.failures()).hasSize(1000);
  }
}
