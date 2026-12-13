package io.dcmknife.core.qr;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.dicom.AttributesJson;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scp.ScpBase;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.Association;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.DataWriter;
import org.dcm4che3.net.DataWriterAdapter;
import org.dcm4che3.net.Dimse;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCFindSCP;
import org.dcm4che3.net.service.BasicCGetSCP;
import org.dcm4che3.net.service.BasicCMoveSCP;
import org.dcm4che3.net.service.BasicQueryTask;
import org.dcm4che3.net.service.BasicRetrieveTask;
import org.dcm4che3.net.service.DicomServiceException;
import org.dcm4che3.net.service.InstanceLocator;
import org.dcm4che3.net.service.QueryTask;
import org.dcm4che3.net.service.RetrieveTask;

/**
 * 基于本地索引的 Query/Retrieve SCP：Patient Root 与 Study Root 的 C-FIND、C-MOVE、C-GET。启动时先同步索引
 * （发出 {@code index_progress} 事件），每次查询发出 {@code qr_query}，每次获取结束发出 {@code qr_retrieve}。
 */
public final class QrScp extends ScpBase {
  private static final int MAX_PRESENTATION_CONTEXTS = 128;

  private final QrScpOptions opts;
  private final QrIndex index;
  private final MoveDestinations destinations;
  private volatile QrQuery query;
  private volatile long indexed;
  /** 停止请求：索引同步在批次之间检查；之后不再开始监听。 */
  private volatile boolean stopping;
  private final Object lifecycle = new Object();

  public QrScp(QrScpOptions opts, QrIndex index, MoveDestinations destinations, EventSink events,
      DiagnosisStore store) {
    super("dcmknife-qrscp", opts.aet(), opts.bindHost(), opts.port(), opts.acceptCallingAets(), events, store);
    this.opts = opts;
    this.index = index;
    this.destinations = destinations;
    ae.setAssociationInitiator(true);
    // C-MOVE 子关联从这条连接发出；不指定时 dcm4che 会绑定到监听地址（界面中为 127.0.0.1），连不上其他机器
    ae.getConnections().getFirst().setClientBindAddress("0.0.0.0");
    for (QrModel model : QrModel.values()) {
      for (String cuid : List.of(model.find, model.move, model.get)) {
        ae.addTransferCapability(new TransferCapability(null, cuid, TransferCapability.Role.SCP, "*"));
      }
    }
    // C-GET 在同一关联上以 SCU 角色发送 C-STORE
    ae.addTransferCapability(new TransferCapability(null, "*", TransferCapability.Role.SCU, "*"));
    registry.addDicomService(new Find());
    registry.addDicomService(new Move());
    registry.addDicomService(new Get());
  }

  /** 先同步索引，再开始监听。同步期间调用 {@link #stop()} 时在下一个批次结束后返回，不再监听。 */
  @Override
  public void start() {
    if (stopping) {
      return;
    }
    index.sync(opts.dir(), p -> events.emit(KnifeEvent.of("index_progress", progress(p))), () -> stopping);
    indexed = index.count(opts.dir());
    query = new QrQuery(index, opts.dir());
    synchronized (lifecycle) {
      if (!stopping) {
        super.start();
      }
    }
  }

  @Override
  public void cancelStart() {
    stopping = true;
  }

  @Override
  public void stop() {
    stopping = true;
    synchronized (lifecycle) {
      super.stop();
    }
  }

  @Override
  protected Map<String, Object> startedData() {
    return data("dir", opts.dir().toString(), "indexed", indexed);
  }

  public static Map<String, Object> progress(IndexProgress p) {
    return data("scanned", p.scanned(), "indexed", p.indexed(), "unchanged", p.unchanged(), "removed", p.removed(),
        "failed", p.failed(), "elapsedMs", p.elapsedMs(), "done", p.done());
  }

  private List<IndexedInstance> locate(QrModel model, Attributes keys) throws DicomServiceException {
    try {
      return query.locate(model, keys);
    } catch (KnifeException e) {
      throw new DicomServiceException(Status.UnableToProcess, e.getMessage());
    }
  }

  private static List<InstanceLocator> locators(List<IndexedInstance> found) {
    List<InstanceLocator> out = new ArrayList<>(found.size());
    for (IndexedInstance i : found) {
      out.add(new InstanceLocator(i.sopClassUid(), i.sopInstanceUid(), i.transferSyntaxUid(),
          i.path().toUri().toString()));
    }
    return out;
  }

  private final class Find extends BasicCFindSCP {
    Find() {
      super(QrModel.PATIENT_ROOT.find, QrModel.STUDY_ROOT.find);
    }

    @Override
    protected QueryTask calculateMatches(Association as, PresentationContext pc, Attributes rq, Attributes keys)
        throws DicomServiceException {
      QrModel model = QrModel.ofFind(rq.getString(Tag.AffectedSOPClassUID));
      List<Attributes> matches;
      try {
        matches = query.find(model, keys);
      } catch (KnifeException e) {
        throw new DicomServiceException(Status.UnableToProcess, e.getMessage());
      }
      events.emit(KnifeEvent.of("qr_query", data("callingAet", as.getCallingAET(), "model", model.name(),
          "level", keys.getString(Tag.QueryRetrieveLevel), "keys", AttributesJson.toSimpleMap(keys),
          "matches", matches.size())));
      var it = matches.iterator();
      return new BasicQueryTask(as, pc, rq, keys) {
        @Override
        protected boolean hasMoreMatches() {
          return it.hasNext();
        }

        @Override
        protected Attributes nextMatch() {
          return it.next();
        }

        @Override
        protected Attributes adjust(Attributes match) {
          return match;
        }
      };
    }
  }

  private final class Move extends BasicCMoveSCP {
    Move() {
      super(QrModel.PATIENT_ROOT.move, QrModel.STUDY_ROOT.move);
    }

    @Override
    protected RetrieveTask calculateMatches(Association as, PresentationContext pc, Attributes rq, Attributes keys)
        throws DicomServiceException {
      String dest = rq.getString(Tag.MoveDestination);
      Node target = destinations.resolve(dest);
      List<InstanceLocator> insts = locators(locate(QrModel.ofMove(rq.getString(Tag.AffectedSOPClassUID)), keys));
      if (insts.isEmpty()) {
        // 没有可发送的实例：不建立子关联，直接以 0 个子操作成功结束
        return new Task(Dimse.C_MOVE_RQ, as, pc, rq, insts, null, dest);
      }
      var request = new AAssociateRQ();
      request.setCallingAET(ae.getAETitle());
      request.setCalledAET(target.aet());
      Map<String, Set<String>> proposed = new LinkedHashMap<>();
      for (InstanceLocator i : insts) {
        proposed.computeIfAbsent(i.cuid, k -> new LinkedHashSet<>()).add(i.tsuid);
      }
      int pcid = 1;
      for (var e : proposed.entrySet()) {
        if (pcid / 2 >= MAX_PRESENTATION_CONTEXTS) {
          break;
        }
        e.getValue().add(UID.ExplicitVRLittleEndian);
        e.getValue().add(UID.ImplicitVRLittleEndian);
        request.addPresentationContext(new PresentationContext(pcid, e.getKey(), e.getValue().toArray(String[]::new)));
        pcid += 2;
      }
      var remote = new Connection();
      remote.setHostname(target.host());
      remote.setPort(target.port());
      Association storeAs;
      try {
        storeAs = ae.connect(ae.getConnections().getFirst(), remote, request);
      } catch (Exception e) {
        throw new DicomServiceException(Status.UnableToPerformSubOperations,
            "无法连接移动目标 " + target.aet() + "@" + target.host() + ":" + target.port() + "：" + e.getMessage());
      }
      return new Task(Dimse.C_MOVE_RQ, as, pc, rq, insts, storeAs, dest);
    }
  }

  private final class Get extends BasicCGetSCP {
    Get() {
      super(QrModel.PATIENT_ROOT.get, QrModel.STUDY_ROOT.get);
    }

    @Override
    protected RetrieveTask calculateMatches(Association as, PresentationContext pc, Attributes rq, Attributes keys)
        throws DicomServiceException {
      List<InstanceLocator> insts = locators(locate(QrModel.ofGet(rq.getString(Tag.AffectedSOPClassUID)), keys));
      return new Task(Dimse.C_GET_RQ, as, pc, rq, insts, as, null);
    }
  }

  /** 逐个发送实例；结束时发出 {@code qr_retrieve} 汇总事件。 */
  private final class Task extends BasicRetrieveTask<InstanceLocator> {
    private final String destination;

    Task(Dimse dimse, Association rqas, PresentationContext pc, Attributes rqCmd, List<InstanceLocator> insts,
        Association storeas, String destination) {
      super(dimse, rqas, pc, rqCmd, insts, storeas);
      this.destination = destination;
      setSendPendingRSP(true);
    }

    /** C-MOVE 没有匹配时不建立子关联，{@code storeas} 为 null。 */
    @Override
    protected void releaseStoreAssociation(Association storeas) {
      if (storeas != null) {
        super.releaseStoreAssociation(storeas);
      }
    }

    /**
     * 只用对方为该 SOP 类接受的、与文件相同的传输语法。传输语法取自发送时的文件，不用索引中的记录：文件可能在索引后
     * 被改写。在这里抛出只让当前子操作失败；默认实现不检查，之后在 C-STORE 时才失败，dcm4che 会把当前及其后的
     * 全部实例都记为失败。
     */
    @Override
    protected String selectTransferSyntaxFor(Association storeas, InstanceLocator inst) throws Exception {
      String tsuid;
      try (var in = new DicomInputStream(inst.getFile())) {
        in.readFileMetaInformation();
        tsuid = in.getTransferSyntax();
      }
      if (storeas.getTransferSyntaxesFor(inst.cuid).contains(tsuid)) {
        return tsuid;
      }
      throw new org.dcm4che3.net.NoPresentationContextException(
          "对方未接受 SOP 类 " + inst.cuid + " 的传输语法 " + tsuid);
    }

    /**
     * 读完数据集即关闭文件，像素等大数据按 URI 在发送时再读。默认实现在子操作失败（如对方未协商该 SOP 类）时
     * 不关闭文件流，Windows 上文件会一直被占用。
     */
    @Override
    protected DataWriter createDataWriter(InstanceLocator inst, String tsuid) throws Exception {
      Attributes attrs;
      try (var in = new DicomInputStream(inst.getFile())) {
        in.setIncludeBulkData(DicomInputStream.IncludeBulkData.URI);
        attrs = in.readDataset();
        if (!tsuid.equals(in.getTransferSyntax())) {
          throw new java.io.IOException("文件 " + inst.getFile() + " 的传输语法在发送前变为 " + in.getTransferSyntax());
        }
      }
      return new DataWriterAdapter(attrs);
    }

    @Override
    protected void close() {
      super.close();
      events.emit(KnifeEvent.of("qr_retrieve", data("callingAet", rqas.getCallingAET(),
          "op", isCMove() ? "C-MOVE" : "C-GET", "destination", destination, "instances", insts.size(),
          "completed", completed.size(), "failed", failed.size(), "warning", warning.size(),
          "canceled", isCanceled())));
    }
  }
}
