package io.dcmknife.testing;

import io.dcmknife.core.config.Node;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.dcm4che3.net.DataWriter;
import org.dcm4che3.net.DataWriterAdapter;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.Dimse;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCGetSCP;
import org.dcm4che3.net.service.BasicCMoveSCP;
import org.dcm4che3.net.service.BasicRetrieveTask;
import org.dcm4che3.net.service.DicomService;
import org.dcm4che3.net.service.DicomServiceException;
import org.dcm4che3.net.service.DicomServiceRegistry;
import org.dcm4che3.net.service.InstanceLocator;
import org.dcm4che3.net.service.RetrieveTask;

/**
 * 测试用的 C-MOVE/C-GET SCP：不看查询键，总是返回构造时给定的全部文件。C-MOVE 的目标 AE 不在映射表中时返回 0xA801。
 * C-GET 在请求方的同一关联上发送 C-STORE，只会使用请求方协商过的 SOP 类。
 */
public final class TestRetrieveScp implements AutoCloseable {
  private final AtomicInteger requestCount = new AtomicInteger();
  private final AtomicInteger cancellations = new AtomicInteger();
  private final CountDownLatch release = new CountDownLatch(1);
  private volatile int pauseAt = -1;
  private volatile String unreadable;

  public TestRetrieveScp unreadableInstance(String uid) {
    unreadable = uid;
    return this;
  }

  /** 指定请求在第二个实例发送之前等待 C-CANCEL，保留真实的在途 C-STORE。 */
  public TestRetrieveScp pauseUntilCancel(int request) {
    pauseAt = request;
    return this;
  }

  public int cancellations() {
    return cancellations.get();
  }

  private final DicomServiceRegistry registry = new DicomServiceRegistry();
  private final List<Attributes> moveKeys = new java.util.concurrent.CopyOnWriteArrayList<>();
  private final List<Attributes> getKeys = new java.util.concurrent.CopyOnWriteArrayList<>();
  private final Device device = new Device("test-retrieve-scp");
  private final ApplicationEntity ae;
  private final Connection conn = new Connection();
  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final ScheduledExecutorService scheduled = Executors.newSingleThreadScheduledExecutor();
  private final List<InstanceLocator> instances = new ArrayList<>();
  private final Map<String, Node> moveDestinations;

  private TestRetrieveScp(String aet, List<Path> files, Map<String, Node> moveDestinations) {
    this.moveDestinations = new LinkedHashMap<>(moveDestinations);
    for (Path f : files) {
      Attributes fmi = TestDicom.readFmi(f);
      instances.add(new InstanceLocator(fmi.getString(Tag.MediaStorageSOPClassUID),
          fmi.getString(Tag.MediaStorageSOPInstanceUID), fmi.getString(Tag.TransferSyntaxUID),
          f.toUri().toString()));
    }
    ae = new ApplicationEntity(aet);
    ae.setAssociationAcceptor(true);
    ae.setAssociationInitiator(true);
    ae.addTransferCapability(new TransferCapability(null, "*", TransferCapability.Role.SCP, "*"));
    ae.addTransferCapability(new TransferCapability(null, "*", TransferCapability.Role.SCU, "*"));
    conn.setHostname("127.0.0.1");
    conn.setPort(TestScp.freePort());
    device.addConnection(conn);
    device.addApplicationEntity(ae);
    ae.addConnection(conn);

    registry.addDicomService(new Move());
    registry.addDicomService(new Get());
    device.setDimseRQHandler(registry);
    device.setExecutor(executor);
    device.setScheduledExecutor(scheduled);
  }

  public static TestRetrieveScp start(String aet, List<Path> files, Map<String, Node> moveDestinations) {
    var scp = new TestRetrieveScp(aet, files, moveDestinations);
    try {
      scp.device.bindConnections();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
    return scp;
  }

  public TestRetrieveScp withService(DicomService service) {
    registry.addDicomService(service);
    return this;
  }

  public List<Attributes> moveKeys() {
    return List.copyOf(moveKeys);
  }

  public List<Attributes> getKeys() {
    return List.copyOf(getKeys);
  }

  public int port() {
    return conn.getPort();
  }

  public String aet() {
    return ae.getAETitle();
  }

  @Override
  public void close() {
    device.unbindConnections();
    executor.shutdownNow();
    scheduled.shutdownNow();
  }

  private final class Move extends BasicCMoveSCP {
    Move() {
      super(UID.StudyRootQueryRetrieveInformationModelMove, UID.PatientRootQueryRetrieveInformationModelMove);
    }

    @Override
    protected RetrieveTask calculateMatches(Association as, PresentationContext pc, Attributes rq,
        Attributes keys) throws DicomServiceException {
      moveKeys.add(new Attributes(keys));
      String dest = rq.getString(Tag.MoveDestination);
      Node target = moveDestinations.get(dest);
      if (target == null) {
        throw new DicomServiceException(Status.MoveDestinationUnknown, "未知的移动目标 " + dest);
      }
      var request = new AAssociateRQ();
      request.setCallingAET(ae.getAETitle());
      request.setCalledAET(target.aet());
      Map<String, LinkedHashSet<String>> proposed = new LinkedHashMap<>();
      for (InstanceLocator i : instances) {
        proposed.computeIfAbsent(i.cuid, k -> new LinkedHashSet<>()).add(i.tsuid);
      }
      int pcid = 1;
      for (Map.Entry<String, LinkedHashSet<String>> e : proposed.entrySet()) {
        e.getValue().add(UID.ImplicitVRLittleEndian);
        request.addPresentationContext(new PresentationContext(pcid, e.getKey(),
            e.getValue().toArray(String[]::new)));
        pcid += 2;
      }
      var remote = new Connection();
      remote.setHostname(target.host());
      remote.setPort(target.port());
      try {
        Association storeAs = ae.connect(conn, remote, request);
        return new InMemoryTask(Dimse.C_MOVE_RQ, as, pc, rq, List.copyOf(instances), storeAs);
      } catch (Exception e) {
        throw new DicomServiceException(Status.UnableToPerformSubOperations, e);
      }
    }
  }

  private final class Get extends BasicCGetSCP {
    Get() {
      super(UID.StudyRootQueryRetrieveInformationModelGet, UID.PatientRootQueryRetrieveInformationModelGet);
    }

    @Override
    protected RetrieveTask calculateMatches(Association as, PresentationContext pc, Attributes rq,
        Attributes keys) {
      getKeys.add(new Attributes(keys));
      return new InMemoryTask(Dimse.C_GET_RQ, as, pc, rq, List.copyOf(instances), as);
    }
  }

  /** 把文件整个读进内存再发送：失败的子操作不会留下打开的文件句柄（Windows 上会让临时目录删不掉）。 */
  private final class InMemoryTask extends BasicRetrieveTask<InstanceLocator> {
    final int number = requestCount.incrementAndGet();
    int sent;

    @Override
    public void onCancelRQ(Association as) {
      super.onCancelRQ(as);
      cancellations.incrementAndGet();
      release.countDown();
    }

    InMemoryTask(Dimse rq, Association rqas, PresentationContext pc, Attributes rqCmd,
        List<InstanceLocator> insts, Association storeas) {
      super(rq, rqas, pc, rqCmd, insts, storeas);
      setSendPendingRSP(pauseAt > 0);
    }

    @Override
    protected DataWriter createDataWriter(InstanceLocator inst, String tsuid) throws Exception {
      if (inst.iuid.equals(unreadable)) throw new IOException("模拟影像读取失败");
      if (number == pauseAt && ++sent == 2) release.await(20, TimeUnit.SECONDS);
      try (var in = new DicomInputStream(inst.getFile())) {
        in.setIncludeBulkData(DicomInputStream.IncludeBulkData.YES);
        return new DataWriterAdapter(in.readDataset());
      }
    }
  }
}
