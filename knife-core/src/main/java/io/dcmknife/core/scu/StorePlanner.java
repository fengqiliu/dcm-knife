package io.dcmknife.core.scu;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.pdu.PresentationContext;

/**
 * 把待发送文件分给各个 worker，并按表示上下文切成批次（每批一个关联）。
 *
 * <ul>
 *   <li>每个唯一的 (SOP 类, 传输语法) 一个 PC；未压缩语法同时提议显式小端和隐式小端，方便对方协商；
 *   <li>每批最多 128 个 PC；
 *   <li>先按 (SOP 类, 传输语法) 排序，再连续切给 parallel 个 worker。
 * </ul>
 */
public final class StorePlanner {
  static final int MAX_PCS = 128;
  static final Set<String> UNCOMPRESSED = Set.of(UID.ImplicitVRLittleEndian, UID.ExplicitVRLittleEndian,
      UID.ExplicitVRBigEndian);

  private StorePlanner() {}

  public static List<List<StoreBatch>> plan(List<StoreItem> items, int parallel) {
    if (items.isEmpty()) {
      return List.of();
    }
    List<StoreItem> sorted = new ArrayList<>(items);
    sorted.sort(Comparator.comparing(StoreItem::sopClassUid, Comparator.nullsFirst(Comparator.naturalOrder()))
        .thenComparing(StoreItem::transferSyntaxUid, Comparator.nullsFirst(Comparator.naturalOrder())));
    int workers = Math.min(Math.max(parallel, 1), sorted.size());
    List<List<StoreBatch>> plan = new ArrayList<>(workers);
    int base = sorted.size() / workers;
    int extra = sorted.size() % workers;
    int from = 0;
    for (int w = 0; w < workers; w++) {
      int size = base + (w < extra ? 1 : 0);
      plan.add(batches(sorted.subList(from, from + size)));
      from += size;
    }
    return plan;
  }

  public static boolean isUncompressed(String ts) {
    return UNCOMPRESSED.contains(ts);
  }

  private static List<StoreBatch> batches(List<StoreItem> items) {
    List<StoreBatch> batches = new ArrayList<>();
    Map<String, PresentationContext> pcs = new LinkedHashMap<>();
    List<StoreItem> current = new ArrayList<>();
    for (StoreItem item : items) {
      String key = item.sopClassUid() + "|" + item.transferSyntaxUid();
      if (!pcs.containsKey(key) && pcs.size() == MAX_PCS) {
        batches.add(new StoreBatch(List.copyOf(pcs.values()), List.copyOf(current)));
        pcs.clear();
        current.clear();
      }
      pcs.computeIfAbsent(key, k -> new PresentationContext(2 * pcs.size() + 1, item.sopClassUid(),
          proposed(item.transferSyntaxUid())));
      current.add(item);
    }
    if (!current.isEmpty()) {
      batches.add(new StoreBatch(List.copyOf(pcs.values()), List.copyOf(current)));
    }
    return batches;
  }

  static String[] proposed(String ts) {
    if (!isUncompressed(ts)) {
      return new String[] {ts};
    }
    Set<String> list = new LinkedHashSet<>();
    list.add(ts);
    list.add(UID.ExplicitVRLittleEndian);
    list.add(UID.ImplicitVRLittleEndian);
    return list.toArray(String[]::new);
  }
}
