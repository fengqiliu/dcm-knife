package io.dcmknife.core.mwl;

import java.io.IOException;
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
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;

/** 测试用的 MPPS SCU（模拟设备），直接使用 dcm4che，不依赖被测代码。 */
public final class TestMppsScu implements AutoCloseable {
  /** 响应的状态和命令集。 */
  public record Rsp(int status, Attributes command) {}

  private final Device device = new Device("test-mpps-scu");
  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final ScheduledExecutorService scheduled = Executors.newSingleThreadScheduledExecutor();
  private final Association as;

  public TestMppsScu(int port, String calledAet) throws Exception {
    Connection local = new Connection();
    ApplicationEntity ae = new ApplicationEntity("CT01");
    device.addConnection(local);
    device.addApplicationEntity(ae);
    ae.addConnection(local);
    device.setExecutor(executor);
    device.setScheduledExecutor(scheduled);
    var rq = new AAssociateRQ();
    rq.setCallingAET("CT01");
    rq.setCalledAET(calledAet);
    rq.addPresentationContext(new PresentationContext(1, UID.ModalityPerformedProcedureStep,
        UID.ExplicitVRLittleEndian, UID.ImplicitVRLittleEndian));
    Connection remote = new Connection();
    remote.setHostname("127.0.0.1");
    remote.setPort(port);
    try {
      as = ae.connect(local, remote, rq);
    } catch (Exception e) {
      close();
      throw e;
    }
  }

  public Rsp create(String iuid, Attributes attrs) throws Exception {
    DimseRSP rsp = as.ncreate(UID.ModalityPerformedProcedureStep, iuid, attrs, null);
    rsp.next();
    return new Rsp(rsp.getCommand().getInt(Tag.Status, -1), rsp.getCommand());
  }

  public Rsp set(String iuid, Attributes attrs) throws Exception {
    DimseRSP rsp = as.nset(UID.ModalityPerformedProcedureStep, iuid, attrs, null);
    rsp.next();
    return new Rsp(rsp.getCommand().getInt(Tag.Status, -1), rsp.getCommand());
  }

  @Override
  public void close() {
    try {
      if (as != null && as.isReadyForDataTransfer()) {
        as.release();
        as.waitForSocketClose();
      }
    } catch (IOException | InterruptedException e) {
      // 测试收尾
    } finally {
      executor.shutdownNow();
      scheduled.shutdownNow();
    }
  }
}
