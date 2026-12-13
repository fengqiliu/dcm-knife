package io.dcmknife.core.qr;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.IntStream;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.service.DicomServiceException;

/**
 * 在 {@link QrIndex} 上做分层查询和获取定位。上级唯一键（无通配符时）用 SQL 预筛，其余键按 DICOM 规则在内存中匹配
 * （人名不区分大小写）。每个结果取该层级中的一个代表实例的属性，计数和 ModalitiesInStudy 由 SQL 统计
 * （实例按 SOP Instance UID 去重，同一实例的多份拷贝只算一次）。
 */
public final class QrQuery {
  private static final int[][] UID_COLUMNS = {
      {Tag.PatientID}, {Tag.StudyInstanceUID}, {Tag.SeriesInstanceUID}, {Tag.SOPInstanceUID}};
  private static final String[] COLUMNS = {"patient_id", "study_iuid", "series_iuid", "sop_iuid"};

  private final QrIndex index;
  private final String root;

  public QrQuery(QrIndex index, Path root) {
    this.index = index;
    this.root = QrIndex.rootKey(root, false);
  }

  /** C-FIND：返回按 {@code keys} 裁剪后的结果（请求了但本级不支持的属性返回空值）。 */
  public List<Attributes> find(QrModel model, Attributes keys) throws DicomServiceException {
    QrLevel level = level(model, keys);
    if (model == QrModel.PATIENT_ROOT && level != QrLevel.PATIENT) {
      require(keys, Tag.PatientID, "Patient Root 在 " + level + " 级查询需要 PatientID");
    }
    if (level == QrLevel.SERIES || level == QrLevel.IMAGE) {
      require(keys, Tag.StudyInstanceUID, level + " 级查询需要 StudyInstanceUID");
    }
    if (level == QrLevel.IMAGE) {
      require(keys, Tag.SeriesInstanceUID, "IMAGE 级查询需要 SeriesInstanceUID");
    }
    int[] allowed = allowed(model, level);
    Attributes matchKeys = matchKeys(keys, allowed);
    List<Object> params = new ArrayList<>();
    String where = where(level, keys, params);
    String sql = """
        SELECT g.n_inst, g.n_series, g.n_study, g.mods, i.header FROM (
          SELECT min(rowid) rid, COUNT(DISTINCT sop_iuid) n_inst, COUNT(DISTINCT series_iuid) n_series,
            COUNT(DISTINCT study_iuid) n_study, group_concat(DISTINCT modality) mods
          FROM instance WHERE %s GROUP BY %s) g JOIN instance i ON i.rowid = g.rid ORDER BY g.rid"""
        .formatted(where, level.column);
    return index.read(c -> {
      List<Attributes> out = new ArrayList<>();
      try (var st = c.prepareStatement(sql)) {
        bind(st, params);
        try (var rs = st.executeQuery()) {
          while (rs.next()) {
            Attributes candidate = candidate(level, allowed, QrIndex.decode(rs.getBytes(5)), rs.getInt(1),
                rs.getInt(2), rs.getInt(3), rs.getString(4));
            if (candidate.matches(matchKeys, true, false)) {
              out.add(response(level, candidate, keys));
            }
          }
        }
      }
      return out;
    });
  }

  /** C-MOVE/C-GET：按本级唯一键（可为 UID 列表）找出全部实例，同一 SOP 实例只取一次。 */
  public List<IndexedInstance> locate(QrModel model, Attributes keys) throws DicomServiceException {
    QrLevel level = level(model, keys);
    require(keys, level.uniqueKey, level + " 级获取需要 " + keyword(level.uniqueKey));
    String[] unique = keys.getStrings(level.uniqueKey);
    if (Arrays.stream(unique).anyMatch(v -> v != null && (v.indexOf('*') >= 0 || v.indexOf('?') >= 0))) {
      throw new DicomServiceException(Status.IdentifierDoesNotMatchSOPClass,
          "获取时 " + keyword(level.uniqueKey) + " 不能使用通配符，请先查询再按具体值获取");
    }
    List<Object> params = new ArrayList<>();
    String sql = "SELECT path, sop_cuid, sop_iuid, ts FROM instance WHERE " + where(level, keys, params)
        + " ORDER BY rowid";
    return index.read(c -> {
      Map<String, IndexedInstance> found = new LinkedHashMap<>();
      try (var st = c.prepareStatement(sql)) {
        bind(st, params);
        try (var rs = st.executeQuery()) {
          while (rs.next()) {
            found.putIfAbsent(rs.getString(3),
                new IndexedInstance(Path.of(rs.getString(1)), rs.getString(2), rs.getString(3), rs.getString(4)));
          }
        }
      }
      return List.copyOf(found.values());
    });
  }

  private static QrLevel level(QrModel model, Attributes keys) throws DicomServiceException {
    QrLevel level = QrLevel.parse(keys.getString(Tag.QueryRetrieveLevel));
    if (level == null || model == QrModel.STUDY_ROOT && level == QrLevel.PATIENT) {
      throw new DicomServiceException(Status.IdentifierDoesNotMatchSOPClass,
          "QueryRetrieveLevel 无效：" + keys.getString(Tag.QueryRetrieveLevel) + "（" + model + "）");
    }
    return level;
  }

  private static void require(Attributes keys, int tag, String message) throws DicomServiceException {
    String[] values = keys.getStrings(tag);
    if (values == null || Arrays.stream(values).allMatch(v -> v == null || v.isBlank())) {
      throw new DicomServiceException(Status.IdentifierDoesNotMatchSOPClass, message);
    }
  }

  private static int[] allowed(QrModel model, QrLevel level) {
    var tags = new TreeSet<Integer>();
    IntStream.of(level.tags).forEach(tags::add);
    if (model == QrModel.PATIENT_ROOT && level != QrLevel.PATIENT) {
      tags.add(Tag.PatientID);
    }
    if (model == QrModel.STUDY_ROOT && level == QrLevel.STUDY) {
      IntStream.of(QrLevel.STUDY_ROOT_PATIENT).forEach(tags::add);
    }
    if (level == QrLevel.SERIES || level == QrLevel.IMAGE) {
      tags.add(Tag.StudyInstanceUID);
    }
    if (level == QrLevel.IMAGE) {
      tags.add(Tag.SeriesInstanceUID);
    }
    return tags.stream().mapToInt(Integer::intValue).toArray();
  }

  /** 只保留本级支持的键，值先按键自己的字符集解码成字符串，避免与索引中不同字符集的原始字节直接比较。 */
  private static Attributes matchKeys(Attributes keys, int[] allowed) {
    var out = new Attributes();
    for (int tag : allowed) {
      if (!keys.contains(tag)) {
        continue;
      }
      VR vr = keys.getVR(tag);
      if (vr == VR.SQ) {
        continue;
      }
      String[] values = keys.getStrings(tag);
      if (values == null || values.length == 0) {
        out.setNull(tag, vr);
      } else {
        out.setString(tag, vr, values);
      }
    }
    return out;
  }

  /**
   * SQL 预筛只用本级及上级的唯一键：分层查询中低于本级的键不参与匹配（PS3.4 C.4.1.2），
   * 否则会错误地缩小结果并少算 NumberOf*Related* 统计。
   */
  private String where(QrLevel level, Attributes keys, List<Object> params) {
    var sql = new StringBuilder(QrIndex.UNDER);
    params.add(UNDER_MARK);
    for (int i = 0; i <= level.ordinal(); i++) {
      String[] values = keys.getStrings(UID_COLUMNS[i][0]);
      if (values == null) {
        continue;
      }
      List<String> exact = Arrays.stream(values).filter(v -> v != null && !v.isBlank()).map(String::strip).toList();
      if (exact.isEmpty() || exact.stream().anyMatch(v -> v.indexOf('*') >= 0 || v.indexOf('?') >= 0)) {
        continue;
      }
      sql.append(" AND ").append(COLUMNS[i]).append(" IN (")
          .append(String.join(",", java.util.Collections.nCopies(exact.size(), "?"))).append(')');
      params.addAll(exact);
    }
    return sql.toString();
  }

  /** 参数列表中代表 {@link QrIndex#UNDER} 两个参数的占位。 */
  private static final Object UNDER_MARK = new Object();

  private void bind(java.sql.PreparedStatement st, List<Object> params) throws java.sql.SQLException {
    int at = 1;
    for (Object p : params) {
      if (p == UNDER_MARK) {
        at = QrIndex.bindUnder(st, at, root);
      } else {
        st.setString(at++, (String) p);
      }
    }
  }

  private static Attributes candidate(QrLevel level, int[] allowed, Attributes header, int instances, int series,
      int studies, String modalities) {
    var a = new Attributes();
    String[] cs = header.getStrings(Tag.SpecificCharacterSet);
    if (cs != null) {
      a.setString(Tag.SpecificCharacterSet, VR.CS, cs);
    }
    a.addSelected(header, allowed);
    switch (level) {
      case PATIENT -> {
        a.setInt(Tag.NumberOfPatientRelatedStudies, VR.IS, studies);
        a.setInt(Tag.NumberOfPatientRelatedSeries, VR.IS, series);
        a.setInt(Tag.NumberOfPatientRelatedInstances, VR.IS, instances);
      }
      case STUDY -> {
        if (modalities != null) {
          a.setString(Tag.ModalitiesInStudy, VR.CS, new TreeSet<>(List.of(modalities.split(","))).toArray(String[]::new));
        }
        a.setInt(Tag.NumberOfStudyRelatedSeries, VR.IS, series);
        a.setInt(Tag.NumberOfStudyRelatedInstances, VR.IS, instances);
      }
      case SERIES -> a.setInt(Tag.NumberOfSeriesRelatedInstances, VR.IS, instances);
      case IMAGE -> {
        // 实例级没有统计属性
      }
    }
    return a;
  }

  private static Attributes response(QrLevel level, Attributes candidate, Attributes keys) {
    var rsp = new Attributes();
    String[] cs = candidate.getStrings(Tag.SpecificCharacterSet);
    if (cs != null) {
      rsp.setString(Tag.SpecificCharacterSet, VR.CS, cs);
    }
    for (int tag : keys.tags()) {
      if (tag == Tag.SpecificCharacterSet || tag == Tag.QueryRetrieveLevel || rsp.contains(tag)) {
        continue;
      }
      if (candidate.contains(tag)) {
        rsp.addSelected(candidate, tag);
      } else {
        rsp.setNull(tag, keys.getVR(tag));
      }
    }
    rsp.setString(Tag.QueryRetrieveLevel, VR.CS, level.name());
    return rsp;
  }

  private static String keyword(int tag) {
    return org.dcm4che3.data.ElementDictionary.keywordOf(tag, null);
  }
}
