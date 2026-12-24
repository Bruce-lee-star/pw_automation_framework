package com.hsbc.cmb.hk.dbb.automation.framework.route.util;

import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.BodyOp;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.ConditionalField;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * FieldReplacer 内容类型感知响应体操作：SET / ADD / REMOVE（JSON / 表单 / XML / 文本），
 * 非适用类型明确失败，单操作失败不影响其它操作。
 */
public class FieldReplacerTest {

    private static BodyOp set(String path, Object value) {
        return new BodyOp(BodyOp.BodyOpType.SET, path, value);
    }

    private static BodyOp add(String path, Object value) {
        return new BodyOp(BodyOp.BodyOpType.ADD, path, value);
    }

    private static BodyOp remove(String path) {
        return new BodyOp(BodyOp.BodyOpType.REMOVE, path, null);
    }

    @Test
    public void jsonReplacementByJsonPath() {
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("application/json"),
                "{\"code\":0,\"data\":{\"name\":\"old\"}}",
                List.of(set("$.data.name", "new"), set("$.data.flag", true)));
        assertTrue(r.failures().isEmpty());
        assertEquals((Object) "{\"code\":0,\"data\":{\"name\":\"new\",\"flag\":true}}", (Object) r.body());
    }

    @Test
    public void jsonArrayAddModifyRemove() {
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("application/json"),
                "[{\"id\":1},{\"id\":2},{\"id\":3}]",
                List.of(set("$[0].id", 10), remove("$[1]"), add("$", Map.of("id", 4))));
        assertTrue(r.failures().isEmpty());
        assertEquals((Object) "[{\"id\":10},{\"id\":3},{\"id\":4}]", (Object) r.body());
    }

    @Test
    public void jsonReplacementMissingPathFailsIndependently() {
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("application/json"),
                "{\"code\":0}",
                List.of(set("$.code", 1), set("$.nope.deep", "x")));
        assertEquals("缺失路径必须记为失败", (long) 1, (long) r.failures().size());
        assertTrue( "成功字段仍生效", r.body().contains("\"code\":1"));
    }

    @Test
    public void jsonOpsSupportAllJsonValueTypes() {
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("application/json"),
                "{\"arr\":[]}",
                List.of(
                        set("$.str", "text"),
                        set("$.num", 42),
                        set("$.bool", true),
                        set("$.nil", null),
                        set("$.obj", Map.of("k", 1)),
                        set("$.list", List.of("a", 2, false)),
                        add("$.arr", "x"),
                        add("$.arr", 3),
                        add("$.arr", Map.of("id", 1))));
        assertTrue(r.failures().isEmpty());
        assertTrue(r.body().contains("\"str\":\"text\""));
        assertTrue(r.body().contains("\"num\":42"));
        assertTrue(r.body().contains("\"bool\":true"));
        assertTrue(r.body().contains("\"nil\":null"));
        assertTrue(r.body().contains("\"obj\":{\"k\":1}"));
        assertTrue(r.body().contains("\"arr\":[\"x\",3,{\"id\":1}]"));
    }

    @Test
    public void conditionalComparesNumbersCollectionsAndNullAcrossTypes() {
        // JSON 解析出的 1 是 Integer；期望值用 Long/Double，列表元素也用 Long
        ConditionalField numberHit = new ConditionalField("$.num",
                ConditionalField.ConditionOp.EQUALS, 1L,
                new BodyOp(BodyOp.BodyOpType.SET, "$.ok", true));
        ConditionalField listHit = new ConditionalField("$.list",
                ConditionalField.ConditionOp.EQUALS, List.of(1L, "a"),
                new BodyOp(BodyOp.BodyOpType.SET, "$.listOk", true));
        ConditionalField containsHit = new ConditionalField("$.list",
                ConditionalField.ConditionOp.CONTAINS, 1.0d,
                new BodyOp(BodyOp.BodyOpType.SET, "$.containsOk", true));
        ConditionalField mapHit = new ConditionalField("$.obj",
                ConditionalField.ConditionOp.EQUALS, Map.of("n", 2L),
                new BodyOp(BodyOp.BodyOpType.SET, "$.mapOk", true));
        ConditionalField nullHit = new ConditionalField("$.nil",
                ConditionalField.ConditionOp.EQUALS, null,
                new BodyOp(BodyOp.BodyOpType.SET, "$.nullOk", true));
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("application/json"),
                "{\"num\":1,\"list\":[1,\"a\"],\"obj\":{\"n\":2},\"nil\":null}",
                List.of(),
                List.of(numberHit, listHit, containsHit, mapHit, nullHit));
        assertTrue(r.failures().isEmpty());
        assertTrue(r.body().contains("\"ok\":true"));
        assertTrue(r.body().contains("\"listOk\":true"));
        assertTrue(r.body().contains("\"containsOk\":true"));
        assertTrue(r.body().contains("\"mapOk\":true"));
        assertTrue(r.body().contains("\"nullOk\":true"));
    }

    @Test
    public void jsonConditionalOperationsUseFluentCondition() {
        ConditionalField hit = new ConditionalField("$[0].status",
                ConditionalField.ConditionOp.EQUALS, "ACTIVE",
                new BodyOp(BodyOp.BodyOpType.ADD, "$", Map.of("id", 9)));
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("application/json"),
                "[{\"id\":1,\"status\":\"ACTIVE\"}]",
                List.of(),
                List.of(hit));
        assertTrue(r.failures().isEmpty());
        assertEquals((Object) "[{\"id\":1,\"status\":\"ACTIVE\"},{\"id\":9}]", (Object) r.body());

        ConditionalField removeHit = new ConditionalField("$[0].status",
                ConditionalField.ConditionOp.NOT_EQUALS, "ACTIVE",
                new BodyOp(BodyOp.BodyOpType.REMOVE, "$[0]", null));
        FieldReplacer.ReplaceResult r2 = FieldReplacer.replace(
                MediaType.parse("application/json"),
                "[{\"id\":1,\"status\":\"LOCKED\"},{\"id\":2}]",
                List.of(),
                List.of(removeHit));
        assertTrue(r2.failures().isEmpty());
        assertEquals((Object) "[{\"id\":2}]", (Object) r2.body());
    }

    @Test
    public void formSetAddRemove() {
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("application/x-www-form-urlencoded"),
                "token=old&count=3",
                List.of(set("token", "new"), set("extra", "added"), add("tag", "a"), remove("count")));
        assertTrue(r.failures().isEmpty());
        assertEquals((Object) "token=new&extra=added&tag=a", (Object) r.body());
    }

    @Test
    public void xmlReplacementByXPathWithXxeProtection() {
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("application/xml"),
                "<root><name>old</name><code>0</code></root>",
                List.of(set("/root/name", "new")));
        assertTrue(r.failures().isEmpty());
        assertTrue( "XPath 文本节点必须被替换", r.body().contains("<name>new</name>"));
        assertFalse(r.body().contains(">old<"));
    }

    @Test
    public void xmlWithDoctypeIsRejectedByXxeGuard() {
        String malicious = "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><root><name>&xxe;</name></root>";
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("application/xml"),
                malicious,
                List.of(set("/root/name", "safe")));
        // XXE 防护下 DOCTYPE 解析必须失败 → 操作失败保留原体（fail-open），绝不解析外部实体
        assertEquals((long) 1, (long) r.failures().size());
        assertTrue(r.failures().get(0).contains("failed"));
    }

    @Test
    public void textReplacementFirstOccurrence() {
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("text/plain"),
                "hello world hello",
                List.of(set("hello", "hi")));
        assertTrue(r.failures().isEmpty());
        assertEquals("只替换首次出现", (Object) "hi world hello", (Object) r.body());
    }

    @Test
    public void binaryBodyRejectedClearly() {
        FieldReplacer.ReplaceResult r = FieldReplacer.replace(
                MediaType.parse("image/png"),
                "binary",
                List.of(set("$.a", "1")));
        assertEquals((long) 1, (long) r.failures().size());
        assertTrue(r.failures().get(0).contains("not applicable"));
        assertEquals("失败保留原体", (Object) "binary", (Object) r.body());
    }
}
