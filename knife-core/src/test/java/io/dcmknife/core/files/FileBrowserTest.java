package io.dcmknife.core.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileBrowserTest {
  @TempDir Path home;
  @TempDir Path dir;

  private FileBrowser browser() {
    return new FileBrowser(AppPaths.resolve(home, null));
  }

  @Test
  void listsDirectoriesFirstThenNamesCaseInsensitive() throws Exception {
    Files.write(dir.resolve("b.dcm"), new byte[3]);
    Files.write(dir.resolve("A.dcm"), new byte[5]);
    Files.createDirectory(dir.resolve("z"));

    var listing = browser().list(dir.toString());

    assertThat(listing.entries()).extracting(FileEntry::name).containsExactly("z", "A.dcm", "b.dcm");
    assertThat(listing.entries()).extracting(FileEntry::size).containsExactly(-1L, 5L, 3L);
    assertThat(listing.entries().get(0).directory()).isTrue();
    assertThat(listing.entries().get(1).path()).isEqualTo(dir.resolve("A.dcm").toAbsolutePath().toString());
    assertThat(listing.truncated()).isFalse();
  }

  @Test
  void linkedDirectoriesAreListedAsDirectories() throws Exception {
    Path target = Files.createDirectory(dir.resolve("target"));
    try {
      Files.createSymbolicLink(dir.resolve("link"), target);
    } catch (Exception e) {
      org.junit.jupiter.api.Assumptions.abort("无法创建符号链接：" + e.getMessage());
    }

    var listing = browser().list(dir.toString());

    assertThat(listing.entries()).extracting(FileEntry::name, FileEntry::directory)
        .contains(org.assertj.core.groups.Tuple.tuple("link", true));
  }

  @Test
  void truncatesLargeDirectories() throws Exception {
    for (int i = 0; i <= FileBrowser.MAX_ENTRIES; i++) {
      Files.createFile(dir.resolve("f" + i));
    }

    var listing = browser().list(dir.toString());

    assertThat(listing.entries()).hasSize(2000);
    assertThat(listing.truncated()).isTrue();
  }

  @Test
  void reportsParent() throws Exception {
    Path sub = Files.createDirectory(dir.resolve("sub"));

    assertThat(browser().list(sub.toString()).parent()).isEqualTo(dir.toAbsolutePath().toString());
  }

  @Test
  void rejectsRelativePath() {
    assertThatThrownBy(() -> browser().list("relative"))
        .isInstanceOfSatisfying(KnifeException.class, e -> {
          assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
          assertThat(e.getMessage()).contains("绝对路径");
        });
  }

  @Test
  void missingDirectoryIsFileNotFound() throws Exception {
    Path file = Files.createFile(dir.resolve("a.dcm"));

    assertThatThrownBy(() -> browser().list(dir.resolve("none").toString()))
        .isInstanceOfSatisfying(KnifeException.class,
            e -> assertThat(e.code()).isEqualTo(ErrorCode.FILE_NOT_FOUND));
    assertThatThrownBy(() -> browser().list(file.toString()))
        .isInstanceOfSatisfying(KnifeException.class,
            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
  }

  @Test
  void rootsStartWithPortableAndUserHome() {
    var roots = browser().roots();

    assertThat(roots).extracting(Root::label).startsWith("便携目录", "用户目录");
    assertThat(roots.get(0).path()).isEqualTo(home.toAbsolutePath().toString());
    assertThat(roots.size()).isGreaterThan(2);
  }
}
