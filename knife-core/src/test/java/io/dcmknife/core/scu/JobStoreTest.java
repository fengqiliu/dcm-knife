package io.dcmknife.core.scu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.result.ErrorCode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JobStoreTest {
  @Test
  void createAppendLoadAndCompletedPaths(@TempDir Path t) throws Exception {
    var paths = AppPaths.resolve(t.resolve("影像 home"), null);
    var node = new NodeSummary("pacs", "PACS", "10.0.0.1", 104, true);
    try (var store = new JobStore(paths)) {
      Job job = store.create(node, List.of(t.resolve("影像 数据")));
      assertThat(job.jobId()).matches("\\d{8}-\\d{6}-[0-9a-f]{4}");
      Path dir = paths.jobs().resolve(job.jobId());
      assertThat(dir.resolve("job.json")).exists();
      store.append(job, new ItemResult("a.dcm", "1", "FAILED", "0xA700", "DIMSE_FAILURE", "x"));
      store.append(job, new ItemResult("a.dcm", "1", "SUCCESS", "0x0000", null, null));
      store.append(job, new ItemResult("b.dcm", "2", "WARNING", "0xB000", null, null));
      store.append(job, new ItemResult("c.dcm", "3", "SUCCESS", "0x0000", null, null));
      store.append(job, new ItemResult("c.dcm", "3", "NOT_SENT", null, null, null));
      store.append(job, new ItemResult("d.dcm", "4", "NOT_SENT", null, null, null));
      assertThat(Files.readAllLines(dir.resolve("items.jsonl"))).hasSize(6);

      Job loaded = store.load(job.jobId());
      assertThat(loaded.node()).isEqualTo(node);
      assertThat(loaded.inputs()).containsExactly(t.resolve("影像 数据"));
      assertThat(store.completedPaths(loaded)).containsExactlyInAnyOrder(Path.of("a.dcm"), Path.of("b.dcm"));
    }
  }

  @Test
  void resumedJobKeepsTlsSettings(@TempDir Path t) throws Exception {
    var tlsNode = new io.dcmknife.core.config.Node("pacs", "PACS", "10.0.0.1", 2762, false, null,
        new io.dcmknife.core.config.Node.TlsConfig(true, true));
    try (var store = new JobStore(AppPaths.resolve(t, null))) {
      Job job = store.create(NodeSummary.of(tlsNode), List.of(t));
      assertThat(store.load(job.jobId()).node().toNode().tls()).isEqualTo(tlsNode.tls());
    }
    assertThat(new NodeSummary("p", "PACS", "h", 104, false).toNode().tls().enabled()).isFalse();
  }

  @Test
  void toleratesTruncatedLastLine(@TempDir Path t) throws Exception {
    var paths = AppPaths.resolve(t, null);
    try (var store = new JobStore(paths)) {
      Job job = store.create(new NodeSummary(null, "PACS", "h", 104, false), List.of(t));
      store.append(job, new ItemResult("a.dcm", "1", "SUCCESS", "0x0000", null, null));
      Files.writeString(paths.jobs().resolve(job.jobId()).resolve("items.jsonl"), "{\"path\":\"b.d",
          java.nio.file.StandardOpenOption.APPEND);
      assertThat(store.completedPaths(job)).containsExactly(Path.of("a.dcm"));
    }
  }

  @Test
  void unknownJob(@TempDir Path t) {
    try (var store = new JobStore(AppPaths.resolve(t, null))) {
      assertThatThrownBy(() -> store.load("20260101-000000-abcd"))
          .extracting("code").isEqualTo(ErrorCode.JOB_NOT_FOUND);
      assertThatThrownBy(() -> store.load("../../etc"))
          .extracting("code").isEqualTo(ErrorCode.JOB_NOT_FOUND);
    }
  }
}
