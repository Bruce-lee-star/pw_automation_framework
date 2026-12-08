package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * {@link LocatorSpec} 结构定位（CSS / XPath）契约单测。
 *
 * <p>盯四件事：canonical ↔ parse 往返无损、{@code ;} 只作分隔符不作内容截断、
 * 显式 nth 不被吞掉、以及 XPath 与 CSS 分属不同策略（不能互相冒充）。</p>
 */
public class LocatorSpecStructureContractTest {

    @Test
    public void cssCanonicalRoundTrips() {
        LocatorSpec spec = LocatorSpec.css("#login-form > .btn");
        assertEquals(LocatorSpec.Strategy.CSS, spec.strategy());
        assertEquals("css=#login-form > .btn", spec.canonical());

        LocatorSpec back = LocatorSpec.parse(spec.canonical());
        assertEquals(LocatorSpec.Strategy.CSS, back.strategy());
        assertEquals("#login-form > .btn", back.css());
    }

    /** 选择器内容里的分号不是属性分隔符：截断会让选择器语法残缺或语义改变，且不报错。 */
    @Test
    public void semicolonInsideSelectorValueIsNotTreatedAsSeparator() {
        LocatorSpec css = LocatorSpec.parse("css=[data-x=\"a;b\"]");
        assertEquals("[data-x=\"a;b\"]", css.css());

        LocatorSpec withNth = LocatorSpec.parse("css=[data-x=\"a;b\"];nth=2");
        assertEquals("[data-x=\"a;b\"]", withNth.css());
        assertTrue(withNth.hasNth());
        assertEquals(2, withNth.nth());
    }

    @Test
    public void xpathIsItsOwnStrategyAndRoundTrips() {
        LocatorSpec spec = LocatorSpec.xpath("//div[@id='x']//button");
        assertEquals(LocatorSpec.Strategy.XPATH, spec.strategy());
        assertEquals("//div[@id='x']//button", spec.xpath());
        assertNull(spec.css());

        LocatorSpec back = LocatorSpec.parse("xpath=//div[@id='x']//button");
        assertEquals(LocatorSpec.Strategy.XPATH, back.strategy());
        assertEquals("//div[@id='x']//button", back.xpath());
    }

    @Test
    public void xpathWithNthAndQuotedSemicolonStaysIntact() {
        LocatorSpec spec = LocatorSpec.parse("xpath=//td[contains(text(),'a;b')];nth=1");
        assertEquals(LocatorSpec.Strategy.XPATH, spec.strategy());
        assertEquals("//td[contains(text(),'a;b')]", spec.xpath());
        assertEquals(1, spec.nth());
    }

    /** CSS 与 XPath 不许互相顶替：`css=//div` 不是 XPath，`xpath=.a` 也不是 CSS。 */
    @Test
    public void strategyIsNeverInferredFromTheValue() {
        assertEquals(LocatorSpec.Strategy.CSS, LocatorSpec.parse("css=//div[@id='x']").strategy());
        assertEquals(LocatorSpec.Strategy.XPATH, LocatorSpec.parse("xpath=.a").strategy());
    }

    @Test
    public void bareSelectorWithoutKeyIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> LocatorSpec.parse("//div[@id='x']"));
        assertThrows(IllegalArgumentException.class, () -> LocatorSpec.parse(".a > .b"));
        assertThrows(IllegalArgumentException.class, () -> LocatorSpec.parse("name=Submit"));
    }

    /** 显式 nth=0 必须保留（否则重复元素批量命中会退化成 strict violation）。 */
    @Test
    public void explicitZeroNthSurvivesRoundTrip() {
        LocatorSpec spec = LocatorSpec.parse("css=.row;nth=0");
        assertTrue(spec.hasNth());
        assertEquals(0, spec.nth());
        assertEquals("css=.row;nth=0", spec.canonical());
    }

    @Test
    public void roleSpecUnaffectedByStructuralKeys() {
        LocatorSpec spec = LocatorSpec.parse("role=button;name=Submit;nth=1");
        assertEquals(LocatorSpec.Strategy.ROLE, spec.strategy());
        assertEquals("button", spec.role());
        assertEquals("Submit", spec.name());
        assertFalse(spec.usesNlsKey());
    }
}