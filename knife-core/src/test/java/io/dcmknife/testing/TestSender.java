package io.dcmknife.testing;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.net.ApplicationEntity;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.DataWriterAdapter;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.DimseRSP;
import org.dcm4che3.net.Priority;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;

/** 测试用的最小 C-STORE 发送端，直接使用 dcm4che，不依赖被测代码。 */
public final class TestSender {
  private TestSender() {}

  /** 发送文件并返回响应状态。关联失败时抛出异常。 */
  public static int send(int port, String calledAet, String callingAet, Path... files) throws Exception {
    int last = -1;
    Device device = new Device("test-sender");
    Connection local = new Connection();
    ApplicationEntity ae = new ApplicationEntity(callingAet);
    device.addConnection(local);
    device.addApplicationEntity(ae);
    ae.addConnection(local);
    ExecutorService executor = Executors.newCachedThreadPool();
    ScheduledExecutorService scheduled = Executors.newSingleThreadScheduledExecutor();
    device.setExecutor(executor);
    device.setScheduledExecutor(scheduled);
    try {
      Attributes[] datasets = new Attributes[files.length];
      String[] tss = new String[files.length];
      var rq = new AAssociateRQ();
      rq.setCallingAET(callingAet);
      rq.setCalledAET(calledAet);
      for (int i = 0; i < files.length; i++) {
        try (var in = new DicomInputStream(files[i].toFile())) {
          in.setIncludeBulkData(DicomInputStream.IncludeBulkData.YES);
          Attributes fmi = in.readFileMetaInformation();
          datasets[i] = in.readDataset();
          tss[i] = fmi == null ? UID.ImplicitVRLittleEndian : fmi.getString(Tag.TransferSyntaxUID);
        }
        rq.addPresentationContext(new PresentationContext(2 * i + 1,
            datasets[i].getString(Tag.SOPClassUID), tss[i]));
      }
      Connection remote = new Connection();
      remote.setHostname("127.0.0.1");
      remote.setPort(port);
      Association as = ae.connect(local, remote, rq);
      try {
        for (int i = 0; i < files.length; i++) {
          Attributes ds = datasets[i];
          DimseRSP rsp = as.cstore(ds.getString(Tag.SOPClassUID), ds.getString(Tag.SOPInstanceUID),
              Priority.NORMAL, new DataWriterAdapter(ds), tss[i]);
          rsp.next();
          last = rsp.getCommand().getInt(Tag.Status, -1);
        }
      } finally {
        if (as.isReadyForDataTransfer()) {
          as.release();
        }
        as.waitForSocketClose();
      }
      return last;
    } catch (IOException e) {
      throw e;
    } finally {
      executor.shutdownNow();
      scheduled.shutdownNow();
    }
  }
}
