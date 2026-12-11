package io.dcmknife.core.scu;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/** 一次发送任务，记录在 {@code data/jobs/<jobId>/job.json}。 */
public record Job(String jobId, NodeSummary node, List<Path> inputs, Instant createdAt) {
  public Job {
    inputs = List.copyOf(inputs);
  }
}
