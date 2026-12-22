package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.ConsoleMessage;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** MCP 诊断策略：只订阅 console error / requestFailed，不默认复用业务监控器。 */
@SuppressWarnings("unchecked")
public class PlaywrightPageObserversTest {

    @Test
    public void consoleErrorReachesSinkAndPageIsDeduplicated() {
        Page page = mock(Page.class);
        List<String> sink = new ArrayList<>();
        PlaywrightPageObservers observers = new PlaywrightPageObservers(true, false);

        observers.attachTo(page, sink::add);
        observers.attachTo(page, sink::add);
        verify(page, times(1)).onConsoleMessage(any());

        org.mockito.ArgumentCaptor<Consumer<ConsoleMessage>> captor =
                org.mockito.ArgumentCaptor.forClass(Consumer.class);
        verify(page).onConsoleMessage(captor.capture());
        ConsoleMessage message = mock(ConsoleMessage.class);
        when(message.type()).thenReturn("error");
        when(message.text()).thenReturn("boom");
        captor.getValue().accept(message);

        assertEquals(List.of("error: boom"), sink);
    }

    @Test
    public void requestFailedStaysAtContextLevel() {
        BrowserContext context = mock(BrowserContext.class);
        List<String> sink = new ArrayList<>();
        PlaywrightPageObservers observers = new PlaywrightPageObservers(true, false);
        observers.attachTo(context, sink::add);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Consumer<Request>> captor =
                org.mockito.ArgumentCaptor.forClass(Consumer.class);
        verify(context).onRequestFailed(captor.capture());
        Request request = mock(Request.class);
        when(request.method()).thenReturn("GET");
        when(request.url()).thenReturn("https://example.test/a");
        when(request.failure()).thenReturn("timeout");
        captor.getValue().accept(request);

        assertEquals(List.of("GET https://example.test/a -> timeout"), sink);
    }

    /** 默认配置只订阅 console error / requestFailed，不得默认新增 response 事件订阅。 */
    @Test
    public void defaultConfigDoesNotSubscribeResponseEvents() {
        String previous = System.getProperty(PlaywrightPageObservers.RESPONSE_DIAGNOSTICS_PROPERTY);
        System.clearProperty(PlaywrightPageObservers.RESPONSE_DIAGNOSTICS_PROPERTY);
        try {
            BrowserContext context = mock(BrowserContext.class);
            PlaywrightPageObservers observers = new PlaywrightPageObservers();
            observers.attachTo(context, text -> {
            });
            verify(context, never()).onResponse(any());
        } finally {
            if (previous == null) {
                System.clearProperty(PlaywrightPageObservers.RESPONSE_DIAGNOSTICS_PROPERTY);
            } else {
                System.setProperty(PlaywrightPageObservers.RESPONSE_DIAGNOSTICS_PROPERTY, previous);
            }
        }
    }

    @Test
    public void responseDiagnosticsStayOptIn() {
        BrowserContext context = mock(BrowserContext.class);
        PlaywrightPageObservers observers = new PlaywrightPageObservers(false, false);
        observers.attachTo(context, text -> {
        });
        verify(context, never()).onResponse(any());

        PlaywrightPageObservers responseOn = new PlaywrightPageObservers(false, true);
        responseOn.attachTo(context, text -> {
        });
        verify(context).onResponse(any());
    }
}
