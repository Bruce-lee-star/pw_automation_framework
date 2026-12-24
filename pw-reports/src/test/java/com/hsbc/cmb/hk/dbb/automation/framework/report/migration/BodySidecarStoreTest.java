package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** 正文旁路：不截断、可寻址、崩溃语义（先写正文后写记录）。 */
class BodySidecarStoreTest {

    @TempDir
    Path roleDir;

    @Test
    @DisplayName("完整正文落盘可原样读回：不截断百万字符")
    void fullBodyRoundTrip() {
        BodySidecarStore store = new BodySidecarStore(roleDir, 64);
        String body = "x".repeat(1_000_000);
        BodySidecarStore.BodyRef ref = store.write("resp", body);

        assertThat(ref.getBytes()).isEqualTo(body.length());
        assertThat(ref.getSidecar()).startsWith("bodies/");
        assertThat(ref.getPreview()).hasSize(64);
        assertThat(store.read(roleDir, ref.getSidecar())).isEqualTo(body);
    }

    @Test
    @DisplayName("sha256 是内容地址：同内容同文件、不同内容不同文件")
    void contentAddressing() {
        BodySidecarStore store = new BodySidecarStore(roleDir, 32);
        BodySidecarStore.BodyRef first = store.write("req", "{\"a\":1}");
        BodySidecarStore.BodyRef again = store.write("req", "{\"a\":1}");
        BodySidecarStore.BodyRef other = store.write("req", "{\"a\":2}");

        assertThat(first.getSha256()).isEqualTo(again.getSha256());
        assertThat(first.getSidecar()).isEqualTo(again.getSidecar());
        assertThat(other.getSha256()).isNotEqualTo(first.getSha256());
        assertThat(BodySidecarStore.sha256("abc".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    @DisplayName("空正文不落盘，返回 empty 引用")
    void emptyBodyShortCircuits() {
        BodySidecarStore store = new BodySidecarStore(roleDir, 32);
        assertThat(store.write("resp", null).isEmpty()).isTrue();
        assertThat(store.write("resp", "").isEmpty()).isTrue();
        assertThat(Files.exists(roleDir.resolve("bodies"))).isFalse();
    }

    @Test
    @DisplayName("预览按 UTF-8 边界截断，不出现半个汉字")
    void previewNeverSplitsMultibyteChar() {
        String chinese = "中文正文";
        String preview = BodySidecarStore.truncateUtf8(chinese, 4);
        assertThat(preview).isEqualTo("中");
        assertThat(preview.getBytes(StandardCharsets.UTF_8)).hasSize(3);
        assertThat(BodySidecarStore.truncateUtf8(chinese, 100)).isEqualTo(chinese);
    }

    @Test
    @DisplayName("缺席正文读回 null，不抛异常（比对器需容忍孤儿/缺失文件）")
    void missingFileReturnsNull() {
        BodySidecarStore store = new BodySidecarStore(roleDir, 32);
        assertThat(store.read(roleDir, "bodies/nope.resp")).isNull();
        assertThat(store.read(roleDir, null)).isNull();
        assertThat(store.read(roleDir, " ")).isNull();
    }

    @Test
    @DisplayName("sidecar 相对路径不得越出 bodies 目录")
    void sidecarReadRejectsPathEscape() throws IOException {
        Files.writeString(roleDir.resolve("secret.txt"), "secret", StandardCharsets.UTF_8);
        BodySidecarStore store = new BodySidecarStore(roleDir, 32);

        assertThat(store.read(roleDir, "../secret.txt")).isNull();
        assertThat(store.read(roleDir, "bodies/../secret.txt")).isNull();
        assertThat(store.read(roleDir, roleDir.resolve("secret.txt").toString())).isNull();
    }
}