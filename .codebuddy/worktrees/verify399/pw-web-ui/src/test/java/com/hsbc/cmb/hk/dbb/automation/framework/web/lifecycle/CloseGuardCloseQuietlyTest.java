package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertTrue;

/**
 * {@link CloseGuard#closeQuietly} 的契约：收尾失败不得升级为调用方异常。
 *
 * <p>这个方法存在的意义就是「关闭出错也要把控制权还回去」，所以「不抛」本身必须被钉死——
 * 一旦它开始外抛，靶场通道与桥接通道的收尾会把一次无关的 close 异常变成用例失败。</p>
 */
public class CloseGuardCloseQuietlyTest {

    @Test
    public void swallowsExceptionFromClose() {
        AtomicBoolean attempted = new AtomicBoolean();

        CloseGuard.closeQuietly("throwing-resource", () -> {
            attempted.set(true);
            throw new IllegalStateException("target already closed");
        });

        assertTrue("close() 必须真的被调用过", attempted.get());
    }

    @Test
    public void closesNormally() {
        AtomicBoolean closed = new AtomicBoolean();

        CloseGuard.closeQuietly("normal-resource", () -> closed.set(true));

        assertTrue(closed.get());
    }

    @Test
    public void ignoresNullResource() {
        CloseGuard.closeQuietly("absent-resource", null);
    }
}
