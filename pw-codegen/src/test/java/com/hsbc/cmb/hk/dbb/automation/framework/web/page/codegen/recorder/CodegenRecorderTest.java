package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.recorder;

import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/** 验证录制器：保序、首次出现去重、空字段键忽略。 */
public class CodegenRecorderTest {

    @Test
    public void recordsInOrderAndDedupesByFirstAppearance() {
        CodegenRecorder r = new CodegenRecorder();
        r.record("k1", "click", "");
        r.record("k2", "fill", "a");
        r.record("k1", "click", "");   // 重复字段键：去重
        r.record("k3", "click", "");
        r.record(null, "click", "");    // 未匹配：忽略
        r.record("", "click", "");      // 空键：忽略

        List<String> keys = r.orderedFieldKeys();
        Assert.assertEquals(List.of("k1", "k2", "k3"), keys);
        // O7：snapshot 也按字段去重，只保留末次动作；首现序不变（k1,k2,k3）。
        Assert.assertEquals(3, r.snapshot().size());
        Assert.assertEquals("k2", r.snapshot().get(1).fieldKey);
        Assert.assertEquals("a", r.snapshot().get(1).value);
    }

    @Test
    public void lastValueWinsForRepeatedFill() {
        CodegenRecorder r = new CodegenRecorder();
        r.record("name", "fill", "A");
        r.record("name", "fill", "AB");
        r.record("name", "fill", "ABC");

        Assert.assertEquals(List.of("name"), r.orderedFieldKeys());
        Assert.assertEquals(1, r.snapshot().size());
        Assert.assertEquals("ABC", r.snapshot().get(0).value);
        Assert.assertEquals(3L, r.snapshot().get(0).seq);
    }

    @Test
    public void emptyRecorder_hasNoKeys() {
        Assert.assertTrue(new CodegenRecorder().orderedFieldKeys().isEmpty());
    }

    /** R5-14：首次判定与写入必须原子完成，contains 不再整体复制集合。 */
    @Test
    public void recordAndReportFirstIsAtomic() {
        CodegenRecorder r = new CodegenRecorder();
        Assert.assertTrue(r.recordAndReportFirst("k", "click", ""));
        Assert.assertFalse(r.recordAndReportFirst("k", "fill", "v"));
        Assert.assertTrue(r.contains("k"));
        Assert.assertFalse(r.contains("missing"));
        Assert.assertEquals(1, r.orderedFieldKeys().size());
        Assert.assertEquals("v", r.snapshot().get(0).value);
        Assert.assertEquals(2L, r.snapshot().get(0).seq);
    }
}
