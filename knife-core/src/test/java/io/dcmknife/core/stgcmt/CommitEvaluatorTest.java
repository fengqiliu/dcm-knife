package io.dcmknife.core.stgcmt;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.qr.QrIndex;
import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.dcm4che3.data.UID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommitEvaluatorTest {
  @TempDir Path dir;

  private Path file(String name) throws Exception {
    Path f = dir.resolve(name);
    Files.writeString(f, "x");
    return f;
  }

  private static CommitFaults faults(Set<String> uids, Integer every) {
    return new CommitFaults(uids, every, 0x0110);
  }

  @Test
  void presentFileWithSameClassSucceeds() throws Exception {
    var mem = new CommitLookup.Memory();
    mem.add("1.1", UID.CTImageStorage, file("a.dcm"));

    CommitOutcome out = CommitEvaluator.evaluate(List.of(new CommitItem(UID.CTImageStorage, "1.1")), mem,
        CommitFaults.NONE);

    assertThat(out.succeeded()).containsExactly(new CommitItem(UID.CTImageStorage, "1.1"));
    assertThat(out.failed()).isEmpty();
  }

  @Test
  void missingInstanceFailsWith0x0112() {
    CommitOutcome out = CommitEvaluator.evaluate(List.of(new CommitItem(UID.CTImageStorage, "9.9")),
        new CommitLookup.Memory(), CommitFaults.NONE);

    assertThat(out.succeeded()).isEmpty();
    assertThat(out.failed()).singleElement().satisfies(f -> {
      assertThat(f.reason()).isEqualTo(0x0112);
      assertThat(f.sopInstanceUid()).isEqualTo("9.9");
      assertThat(f.sopClassUid()).isEqualTo(UID.CTImageStorage);
      assertThat(f.reasonText()).containsPattern("\\p{IsHan}");
    });
  }

  @Test
  void deletedFileFailsWith0x0112() throws Exception {
    var mem = new CommitLookup.Memory();
    Path f = file("a.dcm");
    mem.add("1.1", UID.CTImageStorage, f);
    Files.delete(f);

    CommitOutcome out = CommitEvaluator.evaluate(List.of(new CommitItem(UID.CTImageStorage, "1.1")), mem,
        CommitFaults.NONE);

    assertThat(out.failed()).singleElement().satisfies(x -> {
      assertThat(x.reason()).isEqualTo(0x0112);
      assertThat(x.reasonText()).containsPattern("\\p{IsHan}");
    });
  }

  @Test
  void classMismatchFailsWith0x0119() throws Exception {
    var mem = new CommitLookup.Memory();
    mem.add("1.1", UID.MRImageStorage, file("a.dcm"));

    CommitOutcome out = CommitEvaluator.evaluate(List.of(new CommitItem(UID.CTImageStorage, "1.1")), mem,
        CommitFaults.NONE);

    assertThat(out.failed()).singleElement().satisfies(x -> {
      assertThat(x.reason()).isEqualTo(0x0119);
      assertThat(x.reasonText()).containsPattern("\\p{IsHan}");
    });
  }

  @Test
  void failUidFailsWithConfiguredReason() throws Exception {
    var mem = new CommitLookup.Memory();
    mem.add("1.1", UID.CTImageStorage, file("a.dcm"));
    mem.add("1.2", UID.CTImageStorage, file("b.dcm"));

    CommitOutcome out = CommitEvaluator.evaluate(
        List.of(new CommitItem(UID.CTImageStorage, "1.1"), new CommitItem(UID.CTImageStorage, "1.2")), mem,
        faults(Set.of("1.2"), null));

    assertThat(out.succeeded()).extracting(CommitItem::sopInstanceUid).containsExactly("1.1");
    assertThat(out.failed()).singleElement().satisfies(x -> {
      assertThat(x.sopInstanceUid()).isEqualTo("1.2");
      assertThat(x.reason()).isEqualTo(0x0110);
      assertThat(x.reasonText()).containsPattern("\\p{IsHan}");
    });
  }

  @Test
  void failEveryFailsEveryNth() throws Exception {
    var mem = new CommitLookup.Memory();
    List<CommitItem> items = new ArrayList<>();
    for (int i = 1; i <= 10; i++) {
      mem.add("1." + i, UID.CTImageStorage, file(i + ".dcm"));
      items.add(new CommitItem(UID.CTImageStorage, "1." + i));
    }

    CommitOutcome out = CommitEvaluator.evaluate(items, mem, faults(Set.of(), 3));

    assertThat(out.failed()).extracting(CommitFailure::sopInstanceUid).containsExactly("1.3", "1.6", "1.9");
    assertThat(out.succeeded()).hasSize(7);
  }

  @Test
  void missingAndFaultPrefersRealReason() {
    CommitOutcome out = CommitEvaluator.evaluate(List.of(new CommitItem(UID.CTImageStorage, "9.9")),
        new CommitLookup.Memory(), faults(Set.of("9.9"), 1));

    assertThat(out.failed()).singleElement().extracting(CommitFailure::reason).isEqualTo(0x0112);
  }

  @Test
  void failuresAreCappedAt1000() {
    List<CommitItem> items = new ArrayList<>();
    for (int i = 0; i < 1500; i++) {
      items.add(new CommitItem(UID.CTImageStorage, "2." + i));
    }
    CommitOutcome out = CommitEvaluator.evaluate(items, new CommitLookup.Memory(), CommitFaults.NONE);

    assertThat(out.failed()).hasSize(1500);
    assertThat(CommitEvaluator.cappedFailures(out.failed())).hasSize(1000);
    assertThat(CommitEvaluator.cappedFailures(out.failed().subList(0, 5))).hasSize(5);
  }

  @Test
  void indexLookupOnlyMatchesReceiveDir() throws Exception {
    Path dirA = Files.createDirectories(dir.resolve("a"));
    Path dirB = Files.createDirectories(dir.resolve("ab"));
    String uid = TestDicom.newUid();
    Path inA = TestDicom.ct().sop(uid).write(dirA.resolve("x/1.dcm"));
    TestDicom.ct().sop(uid).write(dirB.resolve("1.dcm"));
    try (QrIndex idx = QrIndex.open(dir.resolve("data/index.db"))) {
      idx.sync(dirA, p -> {}, () -> false);
      idx.sync(dirB, p -> {}, () -> false);

      assertThat(idx.findBySopInstanceUid(dir, uid)).hasSize(2);
      var found = CommitLookup.index(idx, dirA).find(uid);

      assertThat(found).isPresent();
      assertThat(found.get().path().toRealPath()).isEqualTo(inA.toRealPath());
      assertThat(found.get().sopClassUid()).isEqualTo(UID.CTImageStorage);
      assertThat(CommitLookup.index(idx, dirA).find("7.7.7")).isEmpty();
    }
  }
}
