package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.cdp;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.score.LocatorCounter;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.junit.Assert.assertEquals;

/** N-03：装饰层必须把批量预热透传到底层，否则生产链路每次都退化成逐候选 CDP 往返。 */
public class CountingCounterPrefetchTest {

    @Test
    public void prefetchIsDelegatedToUnderlyingCounter() {
        List<Collection<String>> batches = new ArrayList<>();
        LocatorCounter delegate = new LocatorCounter() {
            @Override
            public int count(String cssSelector) {
                return 0;
            }

            @Override
            public void prefetch(Collection<String> selectors) {
                batches.add(new ArrayList<>(selectors));
            }
        };

        new CodegenCdpNodeExtractor.CountingCounter(delegate).prefetch(List.of("#a", "#b"));

        assertEquals(List.of(List.of("#a", "#b")), batches);
    }
}
