package io.dcmknife.core.diag;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import org.dcm4che3.net.pdu.AAssociateRJ;

/** 把 A-ASSOCIATE-RJ 的 source 和 reason 翻译成错误码。 */
public final class RejectExplainer {
  private static final int SOURCE_USER = 1;
  private static final int SOURCE_ACSE = 2;
  private static final int SOURCE_PRESENTATION = 3;

  private RejectExplainer() {}

  public static KnifeError explain(AAssociateRJ rj) {
    ErrorCode code = codeOf(rj.getSource(), rj.getReason());
    String kind = rj.getResult() == AAssociateRJ.RESULT_REJECTED_PERMANENT ? "永久拒绝（permanent）"
        : "临时拒绝（transient），可以稍后重试";
    return code.toError(kind + "，source=" + rj.getSource() + "，reason=" + rj.getReason());
  }

  static ErrorCode codeOf(int source, int reason) {
    return switch (source) {
      case SOURCE_USER -> switch (reason) {
        case AAssociateRJ.REASON_APP_CTX_NAME_NOT_SUPPORTED -> ErrorCode.ASSOC_REJECTED_APP_CONTEXT;
        case AAssociateRJ.REASON_CALLING_AET_NOT_RECOGNIZED -> ErrorCode.ASSOC_REJECTED_CALLING_AE;
        case AAssociateRJ.REASON_CALLED_AET_NOT_RECOGNIZED -> ErrorCode.ASSOC_REJECTED_CALLED_AE;
        default -> ErrorCode.ASSOC_REJECTED_NO_REASON;
      };
      case SOURCE_ACSE -> reason == AAssociateRJ.REASON_PROTOCOL_VERSION_NOT_SUPPORTED
          ? ErrorCode.ASSOC_REJECTED_PROTOCOL_VERSION : ErrorCode.ASSOC_REJECTED_NO_REASON;
      case SOURCE_PRESENTATION -> switch (reason) {
        case AAssociateRJ.REASON_TEMPORARY_CONGESTION -> ErrorCode.ASSOC_REJECTED_CONGESTION;
        case AAssociateRJ.REASON_LOCAL_LIMIT_EXCEEDED -> ErrorCode.ASSOC_REJECTED_LOCAL_LIMIT;
        default -> ErrorCode.ASSOC_REJECTED_NO_REASON;
      };
      default -> ErrorCode.ASSOC_REJECTED_NO_REASON;
    };
  }
}
