package io.dcmknife.core.stgcmt;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.ApplicationEntity;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Commands;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.Dimse;
import org.dcm4che3.net.DimseRSP;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.AbstractDicomService;
import org.dcm4che3.net.service.DicomServiceException;
import org.dcm4che3.net.service.DicomServiceRegistry;

/**
 * 测试用的存储承诺 SCU（模拟设备），直接使用 dcm4che，不依赖被测代码。可以在原关联上等待 N-EVENT-REPORT，
 * 也可以监听一个端口接收对方新开关联发来的报告。
 */
public final class TestCommitScu implements AutoCloseable {
  /** 收到的一份承诺结果。 */
  public record Report(int eventTypeId, Attributes info, boolean newAssociation, String fromAet) {
    public int succeeded() {
      return info.getSequence(Tag.ReferencedSOPSequence) == null ? 0
          : info.getSequence(Tag.ReferencedSOPSequence).size();
    }

    public int failed() {
      return info.getSequence(Tag.FailedSOPSequence) == null ? 0 : info.getSequence(Tag.FailedSOPSequence).size();
    }
  }

  private final Device device = new Device("test-commit-scu");
  private final ApplicationEntity ae;
  private final Connection conn = new Connection();
  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final ScheduledExecutorService scheduled = Executors.newSingleThreadScheduledExecutor();
  private final BlockingQueue<Report> reports = new LinkedBlockingQueue<>();
  /** false 时收到 N-EVENT-REPORT 不回响应（模拟不应答的设备）。 */
  private volatile boolean answerReports = true;
  /** 置位后 {@link #request} 立即释放关联。 */
  private volatile boolean releaseNow;

  public TestCommitScu(String aet) {
    ae = new ApplicationEntity(aet);
    ae.setAssociationAcceptor(true);
    ae.setAssociationInitiator(true);
    ae.addTransferCapability(new TransferCapability(null, UID.StorageCommitmentPushModel,
        TransferCapability.Role.SCU, "*"));
    device.addConnection(conn);
    device.addApplicationEntity(ae);
    ae.addConnection(conn);
    var registry = new DicomServiceRegistry();
    registry.addDicomService(new AbstractDicomService(UID.StorageCommitmentPushModel) {
      @Override
      protected void onDimseRQ(Association as, PresentationContext pc, Dimse dimse, Attributes cmd,
          Attributes data) throws IOException {
        if (dimse != Dimse.N_EVENT_REPORT_RQ) {
          throw new DicomServiceException(Status.UnrecognizedOperation);
        }
        boolean inbound = !as.isRequestor();
        reports.add(new Report(cmd.getInt(Tag.EventTypeID, 0), data == null ? new Attributes() : data, inbound,
            as.getRemoteAET()));
        if (answerReports) {
          as.tryWriteDimseRSP(pc, Commands.mkNEventReportRSP(cmd, Status.Success));
        }
      }
    });
    device.setDimseRQHandler(registry);
    device.setExecutor(executor);
    device.setScheduledExecutor(scheduled);
  }

  /** 之后收到的 N-EVENT-REPORT 一律不回响应；{@link #request} 也不再因收到报告提前释放，保持到 holdMs。 */
  public TestCommitScu ignoreReports() {
    answerReports = false;
    return this;
  }

  /** 让正在 {@link #request} 中保持的关联立即释放。 */
  public void releaseNow() {
    releaseNow = true;
  }

  /** 监听本机空闲端口，接收对方新开关联发来的报告；返回端口。 */
  public int listen() {
    conn.setHostname("127.0.0.1");
    conn.setPort(io.dcmknife.testing.TestScp.freePort());
    try {
      device.bindConnections();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
    return conn.getPort();
  }

  public static List<String> uids(List<CommitItem> items) {
    return items.stream().map(CommitItem::sopInstanceUid).toList();
  }

  /**
   * 发出承诺请求，返回 N-ACTION 响应状态。{@code holdMs} 是收到响应后保持关联的最长时间：期间在原关联上收到报告
   * 就立即释放；为 0 时收到响应后立即释放。没有任何表示上下文被接受时抛出异常。
   */
  public int request(int port, String calledAet, String transactionUid, List<CommitItem> items, long holdMs)
      throws Exception {
    var rq = new AAssociateRQ();
    rq.setCallingAET(ae.getAETitle());
    rq.setCalledAET(calledAet);
    rq.addPresentationContext(new PresentationContext(1, UID.StorageCommitmentPushModel,
        UID.ImplicitVRLittleEndian));
    Connection remote = new Connection();
    remote.setHostname("127.0.0.1");
    remote.setPort(port);
    Association as = ae.connect(conn, remote, rq);
    try {
      Attributes info = new Attributes();
      info.setString(Tag.TransactionUID, VR.UI, transactionUid);
      var seq = info.newSequence(Tag.ReferencedSOPSequence, items.size());
      for (CommitItem item : items) {
        Attributes it = new Attributes(2);
        it.setString(Tag.ReferencedSOPClassUID, VR.UI, item.sopClassUid());
        it.setString(Tag.ReferencedSOPInstanceUID, VR.UI, item.sopInstanceUid());
        seq.add(it);
      }
      DimseRSP rsp = as.naction(UID.StorageCommitmentPushModel, UID.StorageCommitmentPushModelInstance, 1, info,
          null);
      rsp.next();
      int status = rsp.getCommand().getInt(Tag.Status, -1);
      long deadline = System.currentTimeMillis() + holdMs;
      while (System.currentTimeMillis() < deadline && !releaseNow && (reports.isEmpty() || !answerReports)) {
        Thread.sleep(20);
      }
      return status;
    } finally {
      if (as.isReadyForDataTransfer()) {
        as.release();
      }
      as.waitForSocketClose();
    }
  }

  /** 等待一份报告，超时返回 null。 */
  public Report awaitReport(long ms) throws InterruptedException {
    return reports.poll(ms, TimeUnit.MILLISECONDS);
  }

  @Override
  public void close() {
    device.unbindConnections();
    executor.shutdownNow();
    scheduled.shutdownNow();
  }
}
