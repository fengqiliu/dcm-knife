package io.dcmknife.core.qr;

import org.dcm4che3.data.UID;

/** 查询/获取信息模型。 */
public enum QrModel {
  PATIENT_ROOT(UID.PatientRootQueryRetrieveInformationModelFind, UID.PatientRootQueryRetrieveInformationModelMove,
      UID.PatientRootQueryRetrieveInformationModelGet),
  STUDY_ROOT(UID.StudyRootQueryRetrieveInformationModelFind, UID.StudyRootQueryRetrieveInformationModelMove,
      UID.StudyRootQueryRetrieveInformationModelGet);

  final String find;
  final String move;
  final String get;

  QrModel(String find, String move, String get) {
    this.find = find;
    this.move = move;
    this.get = get;
  }

  public static QrModel ofFind(String cuid) {
    return cuid.equals(PATIENT_ROOT.find) ? PATIENT_ROOT : STUDY_ROOT;
  }

  public static QrModel ofMove(String cuid) {
    return cuid.equals(PATIENT_ROOT.move) ? PATIENT_ROOT : STUDY_ROOT;
  }

  public static QrModel ofGet(String cuid) {
    return cuid.equals(PATIENT_ROOT.get) ? PATIENT_ROOT : STUDY_ROOT;
  }
}
