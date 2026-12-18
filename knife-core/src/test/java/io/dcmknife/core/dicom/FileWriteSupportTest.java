package io.dcmknife.core.dicom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileWriteSupportTest {
  @Test
  void writesNewAndReplacesExistingWithoutLeavingPart(@TempDir Path d) throws IOException {
    Path target = d.resolve("影像 数据/out.dcm");
    FileWriteSupport.writeAtomically(target, out -> out.write("one".getBytes(StandardCharsets.UTF_8)));
    FileWriteSupport.writeAtomically(target, out -> out.write("two".getBytes(StandardCharsets.UTF_8)));
    assertThat(Files.readString(target)).isEqualTo("two");
    try (var files = Files.list(target.getParent())) {
      assertThat(files).containsExactly(target);
    }
  }

  @Test
  void failedWriteKeepsOriginalAndRemovesPart(@TempDir Path d) throws IOException {
    Path target = Files.writeString(d.resolve("a.dcm"), "orig");
    assertThatThrownBy(() -> FileWriteSupport.writeAtomically(target, out -> {
      out.write(1);
      throw new IOException("boom");
    })).isInstanceOf(IOException.class);
    assertThat(Files.readString(target)).isEqualTo("orig");
    try (var files = Files.list(d)) {
      assertThat(files).containsExactly(target);
    }
  }

  @Test
  void backupPathSkipsExisting(@TempDir Path d) throws IOException {
    Path f = d.resolve("x.dcm");
    assertThat(FileWriteSupport.backupPath(f)).isEqualTo(d.resolve("x.dcm.bak"));
    Files.createFile(d.resolve("x.dcm.bak"));
    Files.createFile(d.resolve("x.dcm.bak.1"));
    assertThat(FileWriteSupport.backupPath(f)).isEqualTo(d.resolve("x.dcm.bak.2"));
  }

  @Test
  void beforeReplaceSeesNewContentWhileTargetIsUnchanged(@TempDir Path d) throws IOException {
    Path target = Files.writeString(d.resolve("a.dcm"), "orig");
    FileWriteSupport.writeAtomically(target, out -> out.write("new".getBytes(StandardCharsets.UTF_8)), part -> {
      assertThat(Files.readString(part)).isEqualTo("new");
      assertThat(Files.readString(target)).isEqualTo("orig");
    });
    assertThat(Files.readString(target)).isEqualTo("new");
  }

  @Test
  void failedBeforeReplaceKeepsOriginalAndRemovesPart(@TempDir Path d) throws IOException {
    Path target = Files.writeString(d.resolve("a.dcm"), "orig");
    assertThatThrownBy(() -> FileWriteSupport.writeAtomically(target, out -> out.write(1), part -> {
      throw new IOException("boom");
    })).isInstanceOf(IOException.class);
    assertThat(Files.readString(target)).isEqualTo("orig");
    try (var files = Files.list(d)) {
      assertThat(files).containsExactly(target);
    }
  }
}
