package io.dcmknife.core.scu;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.AssociationFailure;
import io.dcmknife.core.net.Connected;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.DimseRSP;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;

/** C-ECHO：只提议 Verification SOP 类 + 隐式小端。停止信号被触发时中止关联，结果为 {@code STOPPED}。 */
public class EchoService {
  private final StopSignal stop;

  public EchoService() {
    this(StopSignal.NEVER);
  }

  public EchoService(StopSignal stop) {
    this.stop = stop;
  }

  /**
   * @param status C-ECHO 的响应状态，关联没有建立时为 null
   */
  public record EchoResult(boolean ok, StatusInfo status, AssociationReport report, KnifeError error) {}

  public EchoResult echo(ScuConnector connector, Node node) {
    var rq = new AAssociateRQ();
    rq.addPresentationContext(new PresentationContext(1, UID.Verification, UID.ImplicitVRLittleEndian));
    Connected conn;
    try {
      conn = connector.connect(node, rq, stop);
    } catch (AssociationFailure f) {
      return new EchoResult(false, null, f.report(), f.error());
    }
    try (conn) {
      StatusInfo status = null;
      KnifeError error = null;
      Runnable detach = stop.onStop(conn.as()::abort);
      try {
        DimseRSP rsp = conn.as().cecho();
        rsp.next();
        int code = rsp.getCommand().getInt(Tag.Status, -1);
        conn.report().operationDone();
        status = StatusExplainer.explain(code);
        if (code != 0) {
          error = ErrorCode.DIMSE_FAILURE.toError("C-ECHO 状态 " + status.hex() + "：" + status.messageZh());
          conn.report().failed(error);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        conn.report().failed(e);
        error = conn.report().error();
      } catch (Exception e) {
        conn.report().failed(e);
        error = conn.report().error();
      } finally {
        detach.run();
      }
      if (error != null && stop.stopped()) {
        error = ErrorCode.STOPPED.toError("已按要求停止，关联已中止");
        conn.report().failed(error);
      }
      AssociationReport report = conn.finish();
      return new EchoResult(error == null, status, report, error);
    }
  }
}
