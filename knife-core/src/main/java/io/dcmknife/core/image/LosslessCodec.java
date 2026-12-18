package io.dcmknife.core.image;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;

/** 一种无损压缩格式的编解码。正式实现依赖发行包中的原生库，测试中可替换。 */
interface LosslessCodec {
  /** 编解码库不可用时抛 {@code CODEC_UNAVAILABLE}。 */
  void checkAvailable();

  /** 把 {@code source} 的像素数据压缩后，连同其余属性写成完整的 DICOM 文件。 */
  void compress(Path source, OutputStream out) throws IOException;

  /** 两个文件解码后的全部帧是否逐像素相同。 */
  boolean samePixels(Path source, Path compressed) throws IOException;
}
