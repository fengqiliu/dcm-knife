package io.dcmknife.core.mwl;

import io.dcmknife.core.dicom.AttributesJson;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.mpps.MppsService;
import io.dcmknife.core.mpps.MppsStore;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scp.ScpBase;
import io.dcmknife.core.scp.ScpSummary;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCFindSCP;
import org.dcm4che3.net.service.BasicQueryTask;
import org.dcm4che3.net.service.DicomServiceException;
import org.dcm4che3.net.service.QueryTask;

/**
 * 由 JSON/CSV 文件驱动的 Modality Worklist SCP。每次查询发出 {@code mwl_query} 事件。默认同时接收 MPPS
 * （N-CREATE/N-SET），保存到 MPPS 目录并与工作列表对照，发出 {@code mpps_received} 事件。
 */
public final class MwlScp extends ScpBase {
  private final MwlScpOptions opts;
  private final WorklistSource source;
  private final MppsService mpps;

  public MwlScp(MwlScpOptions opts, EventSink events, DiagnosisStore store) {
    super("dcmknife-mwlscp", opts.aet(), opts.bindHost(), opts.port(), opts.acceptCallingAets(), events, store);
    this.opts = opts;
    this.source = new WorklistSource(opts.dataFile());
    ae.addTransferCapability(new TransferCapability(null, UID.ModalityWorklistInformationModelFind,
        TransferCapability.Role.SCP, "*"));
    registry.addDicomService(new FindService());
    if (opts.mpps()) {
      ae.addTransferCapability(new TransferCapability(null, UID.ModalityPerformedProcedureStep,
          TransferCapability.Role.SCP, UID.ImplicitVRLittleEndian, UID.ExplicitVRLittleEndian));
      mpps = new MppsService(new MppsStore(opts.mppsDir()), source::entries, events);
      registry.addDicomService(mpps);
    } else {
      mpps = null;
      refuseSopClass(UID.ModalityPerformedProcedureStep);
    }
  }

  @Override
  public void start() {
    source.entries(); // 先检查数据文件，有问题时不启动
    super.start();
  }

  @Override
  protected Map<String, Object> startedData() {
    Map<String, Object> m = data("data", opts.dataFile().toString());
    if (mpps != null) {
      m.put("mpps", true);
      m.put("mppsDir", opts.mppsDir().toString());
    }
    return m;
  }

  @Override
  public ScpSummary summary() {
    ScpSummary s = super.summary();
    return mpps == null ? s : s.withMpps(mpps.created(), mpps.set(), mpps.rejected());
  }

  private final class FindService extends BasicCFindSCP {
    FindService() {
      super(UID.ModalityWorklistInformationModelFind);
    }

    @Override
    protected QueryTask calculateMatches(Association as, PresentationContext pc, Attributes rq, Attributes keys)
        throws DicomServiceException {
      List<Attributes> all;
      try {
        all = source.entries();
      } catch (KnifeException e) {
        throw new DicomServiceException(Status.UnableToProcess, e.getMessage());
      }
      List<Attributes> matches = all.stream().filter(e -> MwlMatcher.matches(e, keys)).toList();
      Map<String, Object> data = data("callingAet", as.getCallingAET(), "keys", AttributesJson.toSimpleMap(keys),
          "matches", matches.size());
      events.emit(KnifeEvent.of("mwl_query", data));
      Iterator<Attributes> it = matches.iterator();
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
          var rsp = new Attributes(match.size());
          rsp.addSelected(match, keys);
          rsp.setString(Tag.SpecificCharacterSet, VR.CS, match.getStrings(Tag.SpecificCharacterSet));
          return rsp;
        }
      };
    }
  }
}
