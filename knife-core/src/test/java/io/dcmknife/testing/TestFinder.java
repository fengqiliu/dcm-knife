package io.dcmknife.testing;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.ApplicationEntity;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.DimseRSP;
import org.dcm4che3.net.Priority;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;

/** 测试用的最小 C-FIND SCU，直接使用 dcm4che。 */
public final class TestFinder {
  private TestFinder() {}

  /** 查询并返回所有 pending 响应的数据集。 */
  public static List<Attributes> find(int port, String calledAet, String cuid, Attributes keys) throws Exception {
    Device device = new Device("test-finder");
    Connection local = new Connection();
    ApplicationEntity ae = new ApplicationEntity("FINDSCU");
    device.addConnection(local);
    device.addApplicationEntity(ae);
    ae.addConnection(local);
    ExecutorService executor = Executors.newCachedThreadPool();
    ScheduledExecutorService scheduled = Executors.newSingleThreadScheduledExecutor();
    device.setExecutor(executor);
    device.setScheduledExecutor(scheduled);
    try {
      var rq = new AAssociateRQ();
      rq.setCallingAET("FINDSCU");
      rq.setCalledAET(calledAet);
      rq.addPresentationContext(new PresentationContext(1, cuid, UID.ExplicitVRLittleEndian,
          UID.ImplicitVRLittleEndian));
      Connection remote = new Connection();
      remote.setHostname("127.0.0.1");
      remote.setPort(port);
      Association as = ae.connect(local, remote, rq);
      List<Attributes> results = new ArrayList<>();
      try {
        DimseRSP rsp = as.cfind(cuid, Priority.NORMAL, keys, null, 0);
        while (rsp.next()) {
          int status = rsp.getCommand().getInt(Tag.Status, -1);
          if (Status.isPending(status)) {
            results.add(rsp.getDataset());
          } else if (status != Status.Success) {
            throw new IllegalStateException("C-FIND 状态 " + Integer.toHexString(status));
          }
        }
      } finally {
        if (as.isReadyForDataTransfer()) {
          as.release();
        }
        as.waitForSocketClose();
      }
      return results;
    } finally {
      executor.shutdownNow();
      scheduled.shutdownNow();
    }
  }
}
