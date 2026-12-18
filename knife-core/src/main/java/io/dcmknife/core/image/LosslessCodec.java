package io.dcmknife.core.image;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;

/** 一种无损压缩格式的编解码。正式实现依赖发行包中的原生库，测试中可替换。 */
interface LosslessCodec {
  /** 编解码库不可用时抛 {@code CODEC_UNAVAILABLE}。 */
  void checkAvailable();

  /** 本机能否解码这种传输语法的源文件。 */
  boolean canDecode(String tsuid);

  /** 把 {@code source} 的像素数据压缩后，连同其余属性写成完整的 DICOM 文件。不关闭 {@code out}。 */
  void compress(Path source, OutputStream out) throws IOException;

  /** {@link #compress} 的输出写完后、核对之前调用，原位修正其中不对的标签。 */
  void finish(Path compressed) throws IOException;

  /** 两个文件解码后的全部帧是否逐像素相同。 */
  boolean samePixels(Path source, Path compressed) throws IOException;
}
