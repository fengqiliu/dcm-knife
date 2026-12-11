package io.dcmknife.core.scu;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.dcm4che3.data.UID;
import org.junit.jupiter.api.Test;

class StorePlannerTest {
  private static StoreItem item(String cuid, String ts) {
    return new StoreItem(Path.of("f" + System.nanoTime() + ".dcm"), cuid, "1.2." + System.nanoTime(), ts, 100);
  }

  private static List<StoreItem> itemsWithDistinctSopClasses(int n) {
    List<StoreItem> items = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      items.add(item("1.2.840.99999." + i, UID.ExplicitVRLittleEndian));
    }
    return items;
  }

  private static List<StoreItem> items(int n) {
    List<StoreItem> items = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      items.add(item(UID.CTImageStorage, UID.ExplicitVRLittleEndian));
    }
    return items;
  }

  @Test
  void groupsPcsAndSplitsOver128() {
    var plan = StorePlanner.plan(itemsWithDistinctSopClasses(200), 1);
    assertThat(plan).hasSize(1);
    assertThat(plan.get(0)).hasSize(2);
    assertThat(plan.get(0)).allSatisfy(b -> assertThat(b.pcs()).hasSizeLessThanOrEqualTo(128));
    assertThat(plan.get(0).get(0).items()).hasSize(128);
    assertThat(plan.get(0).get(0).pcs()).extracting(pc -> pc.getPCID()).doesNotHaveDuplicates()
        .allMatch(id -> id % 2 == 1 && id <= 255);
  }

  @Test
  void samePairSharesOnePc() {
    var batch = StorePlanner.plan(items(50), 1).get(0);
    assertThat(batch).singleElement().satisfies(b -> {
      assertThat(b.pcs()).hasSize(1);
      assertThat(b.items()).hasSize(50);
    });
  }

  @Test
  void uncompressedProposesFallbacks() {
    var pc = StorePlanner.plan(List.of(item(UID.CTImageStorage, UID.ExplicitVRLittleEndian)), 1)
        .get(0).get(0).pcs().get(0);
    assertThat(pc.getTransferSyntaxes()).containsExactly(UID.ExplicitVRLittleEndian, UID.ImplicitVRLittleEndian);
    var big = StorePlanner.plan(List.of(item(UID.CTImageStorage, UID.ExplicitVRBigEndian)), 1)
        .get(0).get(0).pcs().get(0);
    assertThat(big.getTransferSyntaxes())
        .containsExactly(UID.ExplicitVRBigEndian, UID.ExplicitVRLittleEndian, UID.ImplicitVRLittleEndian);
  }

  @Test
  void compressedOnlyItself() {
    var pc = StorePlanner.plan(List.of(item(UID.CTImageStorage, UID.JPEGBaseline8Bit)), 1)
        .get(0).get(0).pcs().get(0);
    assertThat(pc.getTransferSyntaxes()).containsExactly(UID.JPEGBaseline8Bit);
  }

  @Test
  void parallelSplitsWorkers() {
    var plan = StorePlanner.plan(items(10), 3);
    assertThat(plan).hasSize(3);
    assertThat(plan.stream().mapToInt(w -> w.stream().mapToInt(b -> b.items().size()).sum()).sum()).isEqualTo(10);
    assertThat(StorePlanner.plan(items(2), 5)).hasSize(2);
    assertThat(StorePlanner.plan(List.of(), 3)).isEmpty();
  }
}
