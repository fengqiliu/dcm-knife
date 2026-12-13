package io.dcmknife.core.scp;

import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.qr.QrIndex;
import io.dcmknife.core.stgcmt.CommitLookup;
import io.dcmknife.core.stgcmt.CommitService;
import io.dcmknife.core.stgcmt.ReplyTargets;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.PDVInputStream;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCStoreSCP;
import org.dcm4che3.net.service.DicomServiceException;

/**
 * 模拟 PACS 收图的 Storage SCP。收到的影像按患者/检查/序列分目录存放；每个关联生成诊断报告并发出
 * {@code association} 事件；可以固定返回某个失败状态，用来模拟对方出错。给定索引时，收到的文件立即写入 QR 索引。
 *
 * <p>默认同时提供存储承诺（Push Model，SCP 角色）：有索引时按索引判定收图目录里的影像，否则只认本次运行收到的。
 */
public final class StorageScp extends ScpBase {

  private final StorageScpOptions opts;
  private final InstanceReceiver receiver;
  private final QrIndex index;
  /** 未写索引时，存储承诺按本次运行收到的影像判定。 */
  private final CommitLookup.Memory received = new CommitLookup.Memory();
  private final CommitService commit;

  public StorageScp(StorageScpOptions opts, EventSink events, DiagnosisStore store) {
    this(opts, events, store, null);
  }

  /** @param index 收图后同步写入的 QR 索引，null 表示不写 */
  public StorageScp(StorageScpOptions opts, EventSink events, DiagnosisStore store, QrIndex index) {
    this(opts, events, store, index, null);
  }

  /**
   * @param index 收图后同步写入的 QR 索引，null 表示不写
   * @param nodes 存储承诺新开关联回报时查找目标的节点表，null 表示不查
   */
  public StorageScp(StorageScpOptions opts, EventSink events, DiagnosisStore store, QrIndex index,
      NodeStore nodes) {
    this(opts, events, store, index, nodes, CommitService.Timing.DEFAULT);
  }

  /**
   * @param index 收图后同步写入的 QR 索引，null 表示不写
   * @param nodes 存储承诺新开关联回报时查找目标的节点表，null 表示不查
   * @param commitTiming 存储承诺的时限（测试中调小），null 为默认
   */
  public StorageScp(StorageScpOptions opts, EventSink events, DiagnosisStore store, QrIndex index,
      NodeStore nodes, CommitService.Timing commitTiming) {
    super("dcmknife-storescp", opts.aet(), opts.bindHost(), opts.port(), opts.acceptCallingAets(), events, store);
    this.opts = opts;
    this.index = index;
    this.receiver = new InstanceReceiver(new ReceivedFileWriter(opts.dir()), events);
    String[] tss = opts.transferSyntaxes().isEmpty() ? new String[] {"*"}
        : opts.transferSyntaxes().toArray(String[]::new);
    if (opts.sopClasses().isEmpty()) {
      ae.addTransferCapability(new TransferCapability(null, "*", TransferCapability.Role.SCP, tss));
    } else {
      for (String cuid : opts.sopClasses()) {
        ae.addTransferCapability(new TransferCapability(null, cuid, TransferCapability.Role.SCP, tss));
      }
    }
    registry.addDicomService(new StoreService());
    if (opts.commit().enabled()) {
      ae.addTransferCapability(new TransferCapability(null, UID.StorageCommitmentPushModel,
          TransferCapability.Role.SCP, UID.ImplicitVRLittleEndian, UID.ExplicitVRLittleEndian));
      CommitLookup lookup = index == null ? received : CommitLookup.index(index, opts.dir());
      commit = new CommitService(opts.commit(), lookup, events,
          new ReplyTargets(opts.commit().replyTo(), opts.commit().replyPort(), nodes), opts.aet(), store,
          this::onOutboundReport, commitTiming);
      registry.addDicomService(commit);
    } else {
      commit = null;
      refuseSopClass(UID.StorageCommitmentPushModel);
    }
  }

  @Override
  protected Map<String, Object> startedData() {
    Map<String, Object> m = data("dir", opts.dir().toString());
    if (commit != null) {
      m.put("commit", true);
    }
    return m;
  }

  @Override
  protected Duration pendingWorkGrace() {
    return commit == null ? super.pendingWorkGrace() : commit.stopGrace();
  }

  @Override
  protected boolean hasPendingWork() {
    return commit != null && commit.hasPending();
  }

  @Override
  protected boolean hasClosingWork() {
    return commit != null && commit.sending();
  }

  @Override
  protected void abandonPendingWork() {
    if (commit != null) {
      commit.abandonPending();
    }
  }

  @Override
  public ScpSummary summary() {
    ScpSummary s = super.summary();
    return commit == null ? s : s.withCommit(commit.requests(), commit.reportsFailed());
  }

  private final class StoreService extends BasicCStoreSCP {
    StoreService() {
      super("*");
    }

    @Override
    protected void store(Association as, PresentationContext pc, Attributes rq, PDVInputStream data,
        Attributes rsp) throws IOException {
      if (opts.respondStatus() != null) {
        data.skipAll();
        rsp.setInt(Tag.Status, VR.US, opts.respondStatus());
        countFailure();
        receiver.storeFailed(rq.getString(Tag.AffectedSOPInstanceUID), StatusExplainer.explain(opts.respondStatus()));
        return;
      }
      try {
        var written = receiver.receive(as, pc, rq, data);
        countFileStored();
        if (index != null) {
          index.put(opts.dir(), written.path());
        } else {
          received.add(rq.getString(Tag.AffectedSOPInstanceUID), rq.getString(Tag.AffectedSOPClassUID),
              written.path());
        }
      } catch (DicomServiceException e) {
        countFailure();
        throw e;
      }
    }
  }
}
