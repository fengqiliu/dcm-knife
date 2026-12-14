package io.dcmknife.core.stgcmt;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.AssociationFailure;
import io.dcmknife.core.net.Connected;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Commands;
import org.dcm4che3.net.Dimse;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.AbstractDicomService;
import org.dcm4che3.net.service.DicomServiceException;
import org.dcm4che3.util.UIDUtils;

/**
 * 存储承诺 Push Model SCU。每次使用独立的 connector。在请求关联上等本次交易的报告；给了回连端口时，同时监听该端口，
 * 接收 PACS 另开关联送来的报告，先到的有效报告为准。
 */
public final class CommitClient {
  private CommitClient() {}

  /**
   * @param listenPort 监听回连的端口，不监听时为 null
   * @param reportVia 收到有效报告的关联：{@code same} 原关联，{@code new} 另开的关联；没有时为 null
   * @param reportFrom 送来报告的 {@code AE@IP}，没有时为 null
   */
  public record Result(String transactionUid, int requested, int duplicates, int skippedDicomdir,
      String actionStatus, CommitReport report, Integer listenPort, String reportVia, String reportFrom) {}

  public record Response(Result result, AssociationReport diagnosis) {}

  private record Reply(CommitReport report, KnifeError error, String via, String from) {
    Reply(CommitReport report, KnifeError error) {
      this(report, error, null, null);
    }
  }

  public static Response request(ScuConnector connector, Node node, List<Path> paths, int reportTimeoutSeconds,
      StopSignal stop) {
    return request(connector, node, paths, reportTimeoutSeconds, stop, EventSink.NOOP);
  }

  /** 后台任务在 N-ACTION 成功后显示交易号，此时仍未取得承诺结果。 */
  public static Response request(ScuConnector connector, Node node, List<Path> paths, int reportTimeoutSeconds,
      StopSignal stop, EventSink events) {
    return request(connector, node, paths, reportTimeoutSeconds, null, stop, events);
  }

  /**
   * @param listenPort 监听 PACS 另开关联回报的端口，null 或 0 表示只在原关联等待
   * @throws io.dcmknife.core.result.KnifeException 端口被占用等无法监听时，此时没有发出请求
   */
  public static Response request(ScuConnector connector, Node node, List<Path> paths, int reportTimeoutSeconds,
      Integer listenPort, StopSignal stop, EventSink events) {
    CommitInputs inputs = CommitInputs.scan(paths, stop);
    Integer port = listenPort == null || listenPort == 0 ? null : listenPort;
    String tx = UIDUtils.createUID();
    var receiver = new Receiver(tx, inputs.items(), port);
    connector.registerScpService(receiver);
    CommitListener listener = null;
    if (port != null) {
      listener = new CommitListener(connector.callingAet(), port, receiver, connector.diagnosisStore());
      listener.start();
    }
    try {
      return request(connector, node, inputs, tx, receiver, reportTimeoutSeconds, stop, events);
    } finally {
      if (listener != null) listener.stop();
    }
  }

  private static Response request(ScuConnector connector, Node node, CommitInputs inputs, String tx,
      Receiver receiver, int reportTimeoutSeconds, StopSignal stop, EventSink events) {
    var rq = new AAssociateRQ();
    rq.addPresentationContext(new PresentationContext(1, UID.StorageCommitmentPushModel,
        UID.ImplicitVRLittleEndian, UID.ExplicitVRLittleEndian));
    Connected conn;
    try {
      conn = connector.connect(node, rq, stop);
    } catch (AssociationFailure e) {
      return new Response(result(tx, inputs, null, null, receiver), e.report());
    }

    try (conn) {
      Association as = conn.as();
      if (receiver.port == null) {
        as.addAssociationListener(closed -> receiver.replies.offer(new Reply(null,
            ErrorCode.PEER_CLOSED.toError("未收到存储承诺回报，请确认 PACS 支持原关联回报，"
                + "或用 --listen-port 接收另开关联的回报"))));
      }
      Runnable detach = stop.onStop(() -> {
        receiver.replies.offer(new Reply(null, ErrorCode.STOPPED.toError(null)));
        as.abort();
      });
      String status = null;
      CommitReport report = null;
      try {
        Attributes info = CommitService.actionInfo(tx, inputs.items());
        var rsp = as.naction(UID.StorageCommitmentPushModel, UID.StorageCommitmentPushModelInstance, 1, info, null);
        int code = rsp.next() ? rsp.getCommand().getInt(Tag.Status, -1) : -1;
        if (code < 0) {
          conn.report().failed(ErrorCode.DIMSE_FAILURE.toError("N-ACTION 缺少响应状态"));
        } else {
          status = CommitService.hex(code);
          if (code != Status.Success) {
            conn.report().failed(ErrorCode.DIMSE_FAILURE.toError(
                "N-ACTION 状态 " + status + "，" + StatusExplainer.explain(code).messageZh()));
          } else {
            events.emit(KnifeEvent.of("commit_accepted",
                Map.of("result", result(tx, inputs, status, null, receiver))));
            var reply = receiver.await(reportTimeoutSeconds);
            report = reply.report();
            if (report != null) receiver.received = reply;
            if (reply.error() != null) conn.report().failed(reply.error());
          }
        }
        conn.report().operationDone();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        as.abort();
        conn.report().failed(ErrorCode.STOPPED.toError("等待存储承诺时被中断"));
      } catch (IOException e) {
        conn.report().failed(e);
      } finally {
        detach.run();
      }
      if (stop.stopped() && report == null) {
        conn.report().failed(ErrorCode.STOPPED.toError("已停止请求存储承诺"));
      }
      return new Response(result(tx, inputs, status, report, receiver), conn.finish());
    }
  }

  private static Result result(String tx, CommitInputs inputs, String status, CommitReport report,
      Receiver receiver) {
    Reply got = report == null ? null : receiver.received;
    return new Result(tx, inputs.items().size(), inputs.duplicates(), inputs.skippedDicomdir(), status, report,
        receiver.port, got == null ? null : got.via(), got == null ? null : got.from());
  }

  private static final class Receiver extends AbstractDicomService {
    final ArrayBlockingQueue<Reply> replies = new ArrayBlockingQueue<>(1);
    private final String tx;
    private final List<CommitItem> items;
    final Integer port;
    volatile Reply received;

    Receiver(String tx, List<CommitItem> items, Integer port) {
      super(UID.StorageCommitmentPushModel);
      this.tx = tx;
      this.items = items;
      this.port = port;
    }

    Reply await(int seconds) throws InterruptedException {
      var reply = replies.poll(seconds, TimeUnit.SECONDS);
      if (reply == null) {
        return new Reply(null, ErrorCode.COMMIT_REPORT_TIMEOUT.toError(seconds + " 秒" + (port == null ? ""
            : "内原关联和回连端口 " + port + " 都没有收到回报；请确认 PACS 中登记的本机 AE、IP 和端口 " + port)));
      }
      if (reply.report() != null && reply.report().failed() > 0) {
        return new Reply(reply.report(), ErrorCode.COMMIT_FAILED.toError(reply.report().failed() + " 个实例失败"),
            reply.via(), reply.from());
      }
      return reply;
    }

    @Override
    protected void onDimseRQ(Association as, PresentationContext pc, Dimse dimse, Attributes cmd, Attributes data)
        throws IOException {
      if (dimse != Dimse.N_EVENT_REPORT_RQ) {
        throw new DicomServiceException(Status.UnrecognizedOperation);
      }
      boolean viaNew = !as.isRequestor();
      if (viaNew && (data == null || !tx.equals(data.getString(Tag.TransactionUID)))) {
        // 回连端口上可能收到之前请求的迟到回报：拒绝它并继续等待本次交易。
        as.writeDimseRSP(pc, Commands.mkNEventReportRSP(cmd, Status.ProcessingFailure));
        return;
      }
      String via = viaNew ? "new" : "same";
      String from = as.getRemoteAET() + "@" + as.getSocket().getInetAddress().getHostAddress();
      Reply reply;
      try {
        reply = new Reply(CommitReport.parse(tx, items, cmd, data), null, via, from);
      } catch (IllegalArgumentException e) {
        reply = new Reply(null, ErrorCode.INVALID_COMMIT_REPORT.toError(e.getMessage()), via, from);
      }
      // 先回 N-EVENT-REPORT-RSP，再唤醒请求方释放关联。
      int status = reply.error() == null ? Status.Success : Status.ProcessingFailure;
      as.writeDimseRSP(pc, Commands.mkNEventReportRSP(cmd, status));
      replies.offer(reply);
    }
  }
}
