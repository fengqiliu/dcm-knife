package io.dcmknife.core.scu;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.ProductionGuard;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.dicom.DicomFiles;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.net.AssociationFailure;
import io.dcmknife.core.net.Connected;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.result.BatchSummary.FileFailure;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomInputStream.IncludeBulkData;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.DataWriter;
import org.dcm4che3.net.DataWriterAdapter;
import org.dcm4che3.net.DimseRSP;
import org.dcm4che3.net.InputStreamDataWriter;
import org.dcm4che3.net.Priority;
import org.dcm4che3.net.pdu.AAssociateRQ;

/**
 * 批量 C-STORE：扫描 → 生产保护 → 规划批次 → 每个 worker 依次发送自己的批次，每个文件的结果立即写入任务记录。
 * 关联中途出错时，当前文件记为失败，该 worker 剩余的文件记为 NOT_SENT，之后可以用任务号续传。
 */
public class StoreService {
  static final int PROGRESS_EVERY = 100;

  /** 每个 worker 用一个自己的 connector。 */
  @FunctionalInterface
  public interface ScuConnectorFactory {
    ScuConnector create();
  }

  private final AppPaths paths;
  private final ScuConnectorFactory connectors;
  private final List<Node> knownNodes;

  public StoreService(AppPaths paths, ScuConnectorFactory connectors) {
    this(paths, connectors, List.of());
  }

  /** @param knownNodes 节点配置；目标地址与其中某个生产节点相同时按该生产节点要求确认 */
  public StoreService(AppPaths paths, ScuConnectorFactory connectors, List<Node> knownNodes) {
    this.paths = paths;
    this.connectors = connectors;
    this.knownNodes = List.copyOf(knownNodes);
  }

  public StoreResult run(StoreRequest req, EventSink events) {
    return run(req, events, StopSignal.NEVER);
  }

  /** 与 {@link #run(StoreRequest, EventSink)} 相同；{@code stop} 被触发后不再发送新文件，其余文件记为 NOT_SENT（STOPPED）。 */
  public StoreResult run(StoreRequest req, EventSink events, StopSignal stop) {
    long start = System.nanoTime();
    try (JobStore jobs = new JobStore(paths)) {
      Job job;
      Node node;
      List<Path> inputs;
      if (req.resumeJobId() != null) {
        job = jobs.load(req.resumeJobId());
        node = req.node() != null ? req.node() : job.node().toNode();
        inputs = job.inputs();
      } else {
        if (req.node() == null) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请指定目标节点");
        }
        if (req.inputs().isEmpty()) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请指定要发送的文件或目录");
        }
        node = req.node();
        inputs = req.inputs();
        job = null;
      }
      ProductionGuard.check(node, knownNodes, req.confirmProduction());

      StoreScanner.ScanResult scan = StoreScanner.scan(inputs, events, stop);
      if (job == null) {
        job = jobs.create(NodeSummary.of(node), inputs);
      }
      if (stop.stopped()) {
        // 发送前就已停止：只计数，不为每个文件写记录（10 万个文件时逐条写入要花很久），续传时这些文件都会再发
        int remaining = remainingCount(inputs, req.resumeJobId() != null ? jobs.completedPaths(job) : Set.of());
        var run = new Run(job, jobs, events, remaining, stop);
        run.stoppedRemaining(remaining);
        run.finalProgress();
        return run.result(NodeSummary.of(node), (System.nanoTime() - start) / 1_000_000);
      }
      List<StoreItem> items = scan.items();
      List<FileFailure> skipped = scan.skipped();
      if (req.resumeJobId() != null) {
        Set<Path> done = jobs.completedPaths(job);
        items = items.stream().filter(i -> !done.contains(absolute(i.path()))).toList();
        skipped = skipped.stream().filter(s -> !done.contains(absolute(Path.of(s.path())))).toList();
      }

      var run = new Run(job, jobs, events, items.size() + skipped.size(), stop);
      for (FileFailure s : skipped) {
        run.record(new ItemResult(absolute(Path.of(s.path())).toString(), null, ItemResult.SKIPPED, null,
            s.code(), s.message()));
      }
      List<List<StoreBatch>> plan = StorePlanner.plan(items, req.parallel());
      runWorkers(plan, node, run);
      run.finalProgress();
      return run.result(NodeSummary.of(node), (System.nanoTime() - start) / 1_000_000);
    }
  }

  private void runWorkers(List<List<StoreBatch>> plan, Node node, Run run) {
    if (plan.isEmpty()) {
      return;
    }
    if (plan.size() == 1) {
      worker(plan.getFirst(), node, run);
      return;
    }
    ExecutorService pool = Executors.newFixedThreadPool(plan.size(), r -> {
      Thread t = new Thread(r, "dcmknife-store-worker");
      t.setDaemon(true);
      return t;
    });
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (List<StoreBatch> batches : plan) {
        futures.add(pool.submit(() -> worker(batches, node, run)));
      }
      for (Future<?> f : futures) {
        try {
          f.get();
        } catch (ExecutionException e) {
          throw new KnifeException(ErrorCode.INTERNAL_ERROR, "发送线程出错：" + e.getCause(), e.getCause());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new KnifeException(ErrorCode.INTERNAL_ERROR, "发送被中断", e);
        }
      }
    } finally {
      pool.shutdownNow();
    }
  }

  /** 依次处理一个 worker 的批次；一旦出错，后续文件都记为 NOT_SENT。 */
  private void worker(List<StoreBatch> batches, Node node, Run run) {
    boolean broken = false;
    try (ScuConnector connector = connectors.create()) {
      for (StoreBatch batch : batches) {
        if (broken) {
          notSent(batch.items(), run);
          continue;
        }
        if (run.stop.stopped()) {
          stopped(batch.items(), run);
          continue;
        }
        broken = !sendBatch(connector, batch, node, run);
      }
    }
  }

  /** @return 关联是否正常结束 */
  private boolean sendBatch(ScuConnector connector, StoreBatch batch, Node node, Run run) {
    var rq = new AAssociateRQ();
    batch.pcs().forEach(rq::addPresentationContext);
    Connected conn;
    try {
      conn = connector.connect(node, rq);
    } catch (AssociationFailure f) {
      run.association(f.report());
      for (StoreItem item : batch.items()) {
        run.record(failed(item, null, f.error()));
      }
      return false;
    }
    int index = 0;
    boolean ok = true;
    try {
      for (; index < batch.items().size(); index++) {
        if (run.stop.stopped()) {
          stopped(batch.items().subList(index, batch.items().size()), run);
          break;
        }
        StoreItem item = batch.items().get(index);
        try {
          run.record(sendOne(conn.as(), item));
        } catch (FileProblem p) {
          run.record(failed(item, null, p.error));
        }
      }
      conn.report().operationDone();
    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      conn.report().failed(e);
      run.record(failed(batch.items().get(index), null, conn.report().error()));
      notSent(batch.items().subList(index + 1, batch.items().size()), run);
      conn.as().abort();
      ok = false;
    }
    run.association(conn.finish());
    return ok;
  }

  /** 发送单个文件。关联层面的异常向上抛；只影响这个文件的问题抛 {@link FileProblem}。 */
  private ItemResult sendOne(Association as, StoreItem item) throws IOException, InterruptedException,
      FileProblem {
    Set<String> accepted = as.getTransferSyntaxesFor(item.sopClassUid());
    String ts = item.transferSyntaxUid();
    DimseRSP rsp;
    if (accepted.contains(ts)) {
      try (DicomInputStream in = new DicomInputStream(item.path().toFile())) {
        in.readFileMetaInformation();
        rsp = cstore(as, item, new InputStreamDataWriter(in), ts);
      }
    } else {
      String target = StorePlanner.isUncompressed(ts)
          ? accepted.stream().filter(StorePlanner::isUncompressed).findFirst().orElse(null) : null;
      if (target == null) {
        throw new FileProblem(ErrorCode.NO_ACCEPTED_PRESENTATION_CONTEXT.toError(
            "对方不接受 " + item.sopClassUid() + " 的传输语法 " + ts));
      }
      Attributes ds = readDataset(item);
      rsp = cstore(as, item, new DataWriterAdapter(ds), target);
    }
    int code = rsp.getCommand().getInt(Tag.Status, -1);
    StatusInfo info = StatusExplainer.explain(code);
    String path = absolute(item.path()).toString();
    return switch (info.category()) {
      case SUCCESS -> new ItemResult(path, item.sopInstanceUid(), ItemResult.SUCCESS, info.hex(), null, null);
      case WARNING -> new ItemResult(path, item.sopInstanceUid(), ItemResult.WARNING, info.hex(), null,
          info.messageZh());
      default -> new ItemResult(path, item.sopInstanceUid(), ItemResult.FAILED, info.hex(),
          ErrorCode.DIMSE_FAILURE.name(), info.hex() + " " + info.messageZh()
              + (info.hintZh().isEmpty() ? "" : "；" + info.hintZh()));
    };
  }

  private static DimseRSP cstore(Association as, StoreItem item, DataWriter writer, String ts)
      throws IOException, InterruptedException {
    DimseRSP rsp = as.cstore(item.sopClassUid(), item.sopInstanceUid(), Priority.NORMAL, writer, ts);
    rsp.next();
    return rsp;
  }

  private static Attributes readDataset(StoreItem item) throws FileProblem {
    try (DicomInputStream in = new DicomInputStream(item.path().toFile())) {
      in.setIncludeBulkData(IncludeBulkData.YES);
      in.readFileMetaInformation();
      return in.readDataset();
    } catch (IOException e) {
      throw new FileProblem(ErrorCode.IO_ERROR.toError("读取 " + item.path() + " 失败：" + e.getMessage()));
    }
  }

  private static ItemResult failed(StoreItem item, String status, KnifeError e) {
    return new ItemResult(absolute(item.path()).toString(), item.sopInstanceUid(), ItemResult.FAILED, status,
        e.code(), e.message());
  }

  private static void notSent(List<StoreItem> items, Run run) {
    for (StoreItem item : items) {
      run.record(new ItemResult(absolute(item.path()).toString(), item.sopInstanceUid(), ItemResult.NOT_SENT,
          null, null, "关联中断，未发送"));
    }
  }

  /** 停止后剩下的文件只计入未发送，不写任务记录也不逐个发事件；续传时按任务记录判断，它们都会再发。 */
  private static void stopped(List<StoreItem> items, Run run) {
    run.stoppedRemaining(items.size());
  }

  private static int remainingCount(List<Path> inputs, Set<Path> done) {
    try (var files = DicomFiles.walk(inputs)) {
      return (int) files.filter(p -> !done.contains(absolute(p))).count();
    }
  }

  static Path absolute(Path p) {
    return p.toAbsolutePath().normalize();
  }

  /** 只影响单个文件的问题（读文件失败、没有可用的 PC），关联继续使用。 */
  private static final class FileProblem extends Exception {
    final transient KnifeError error;

    FileProblem(KnifeError error) {
      super(error.message());
      this.error = error;
    }
  }

  /** 一次运行的计数、事件和任务记录。 */
  private static final class Run {
    private final Job job;
    private final JobStore jobs;
    private final EventSink events;
    private final int total;
    private final AtomicInteger done = new AtomicInteger();
    private final AtomicInteger succeeded = new AtomicInteger();
    private final AtomicInteger warnings = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();
    private final AtomicInteger notSent = new AtomicInteger();
    private final AtomicInteger skipped = new AtomicInteger();
    private final List<ItemResult> failures = Collections.synchronizedList(new ArrayList<>());
    private final List<AssociationReport> associations = Collections.synchronizedList(new ArrayList<>());

    private final StopSignal stop;

    Run(Job job, JobStore jobs, EventSink events, int total, StopSignal stop) {
      this.stop = stop;
      this.job = job;
      this.jobs = jobs;
      this.events = events;
      this.total = total;
    }

    void record(ItemResult r) {
      jobs.append(job, r);
      switch (r.result()) {
        case ItemResult.SUCCESS -> succeeded.incrementAndGet();
        case ItemResult.WARNING -> warnings.incrementAndGet();
        case ItemResult.FAILED -> failed.incrementAndGet();
        case ItemResult.NOT_SENT -> notSent.incrementAndGet();
        default -> skipped.incrementAndGet();
      }
      if (!ItemResult.SUCCESS.equals(r.result()) && !ItemResult.WARNING.equals(r.result())) {
        synchronized (failures) {
          if (failures.size() < StoreResult.MAX_FAILURES) {
            failures.add(r);
          }
        }
      }
      Map<String, Object> data = new LinkedHashMap<>();
      data.put("path", r.path());
      data.put("sopInstanceUid", r.sopInstanceUid());
      data.put("result", r.result());
      data.put("status", r.status());
      data.put("code", r.code());
      data.put("message", r.message());
      events.emit(KnifeEvent.of("file_result", data));
      if (done.incrementAndGet() % PROGRESS_EVERY == 0) {
        progress();
      }
    }

    void stoppedRemaining(int count) {
      notSent.addAndGet(count);
      done.addAndGet(count);
    }

    void association(AssociationReport report) {
      associations.add(report);
      Map<String, Object> data = new LinkedHashMap<>();
      data.put("report", report);
      events.emit(KnifeEvent.of("association", data));
    }

    void progress() {
      Map<String, Object> data = new LinkedHashMap<>();
      data.put("done", done.get());
      data.put("total", total);
      data.put("failed", failed.get() + notSent.get());
      events.emit(KnifeEvent.of("progress", data));
    }

    void finalProgress() {
      if (done.get() == 0 || done.get() % PROGRESS_EVERY != 0) {
        progress();
      }
    }

    StoreResult result(NodeSummary node, long durationMs) {
      return new StoreResult(job.jobId(), node, total, succeeded.get(), warnings.get(), failed.get(),
          notSent.get(), skipped.get(), List.copyOf(failures), List.copyOf(associations), durationMs);
    }
  }
}
