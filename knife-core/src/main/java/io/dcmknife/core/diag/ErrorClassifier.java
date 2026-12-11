package io.dcmknife.core.diag;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import java.io.EOFException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;
import org.dcm4che3.net.pdu.AAbort;
import org.dcm4che3.net.pdu.AAssociateRJ;

/** 把网络和 DICOM 关联中的异常归类为稳定的错误码。会沿 cause 链查找可识别的异常。 */
public final class ErrorClassifier {
  private static final int MAX_DEPTH = 10;

  private ErrorClassifier() {}

  public static KnifeError classify(Throwable t) {
    Throwable cur = t;
    for (int depth = 0; cur != null && depth < MAX_DEPTH; depth++, cur = cur.getCause()) {
      KnifeError e = classifyOne(cur);
      if (e != null) {
        return e;
      }
    }
    return ErrorCode.INTERNAL_ERROR.toError(t.getClass().getSimpleName()
        + (t.getMessage() == null ? "" : "：" + t.getMessage()));
  }

  private static KnifeError classifyOne(Throwable t) {
    String msg = t.getMessage() == null ? "" : t.getMessage();
    String lower = msg.toLowerCase(Locale.ROOT);
    if (t instanceof KnifeException k) {
      return k.toError();
    }
    if (t instanceof AAssociateRJ rj) {
      return RejectExplainer.explain(rj);
    }
    if (t instanceof AAbort abort) {
      return ErrorCode.ASSOC_ABORTED.toError(abortSource(abort.getSource()) + "，原因："
          + abortReason(abort.getReason()));
    }
    if (t instanceof ConnectException) {
      return ErrorCode.CONNECTION_REFUSED.toError(msg);
    }
    if (t instanceof UnknownHostException) {
      return ErrorCode.UNKNOWN_HOST.toError(msg);
    }
    if (t instanceof NoRouteToHostException) {
      return ErrorCode.HOST_UNREACHABLE.toError(msg);
    }
    if (lower.contains("timeout for receiving a-associate-ac")) {
      return ErrorCode.ASSOCIATE_TIMEOUT.toError(msg);
    }
    if (lower.contains("response") && (t instanceof SocketTimeoutException || lower.contains("timeout"))) {
      return ErrorCode.RESPONSE_TIMEOUT.toError(msg);
    }
    if (t instanceof SocketTimeoutException) {
      return ErrorCode.CONNECT_TIMEOUT.toError(msg);
    }
    if (t instanceof EOFException
        || t instanceof SocketException && (lower.contains("connection reset")
            || lower.contains("broken pipe") || lower.contains("socket closed"))) {
      return ErrorCode.PEER_CLOSED.toError(msg.isEmpty() ? t.getClass().getSimpleName() : msg);
    }
    return null;
  }

  static String abortSource(int source) {
    return switch (source) {
      case 0 -> "由服务使用方（对方或本机程序）发起";
      case 2 -> "由服务提供方（DICOM 协议层）发起";
      default -> "来源 " + source;
    };
  }

  static String abortReason(int reason) {
    return switch (reason) {
      case 0 -> "未指定";
      case 1 -> "收到无法识别的 PDU";
      case 2 -> "收到不应出现的 PDU";
      case 4 -> "无法识别的 PDU 参数";
      case 5 -> "不应出现的 PDU 参数";
      case 6 -> "PDU 参数值无效";
      default -> "reason=" + reason;
    };
  }
}
