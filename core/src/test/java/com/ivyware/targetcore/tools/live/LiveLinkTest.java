package com.ivyware.targetcore.tools.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ivyware.targetcore.tools.debug.FakeDebugLink;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The LSP's own attachment over the fake node: watch, count, poll queue depths, detach. */
class LiveLinkTest {
    @Test
    void attachCountsTrafficPollsQueuesAndDetaches() throws Exception {
        FakeDebugLink link = new FakeDebugLink();
        LiveStats stats = new LiveStats();
        CountDownLatch changed = new CountDownLatch(1);
        LiveLink live = LiveLink.attach(link, null, stats, m -> { });
        live.setOnChange(changed::countDown);
        assertEquals(4242, live.hello().pid());
        assertTrue(link.requests.contains("DbgWatch 1"), link.requests.toString());

        link.push(FakeDebugLink.msg(1, "Lan.P.Web", "route", "WebData", ""),
                FakeDebugLink.msg(2, "Lan", "dispatch", "WebData", "corr:uint64=1"),
                FakeDebugLink.msg(3, "Lan", "dispatch", "WebData", "corr:uint64=2"));
        assertTrue(changed.await(LiveLink.POLL_MS * 3, TimeUnit.MILLISECONDS), "onChange after new traffic");
        LiveStats.TopicStats s = stats.of("WebData").orElseThrow();
        assertEquals(2, s.count(), "a route record is not a delivery");
        assertEquals(List.of("Lan"), s.hubs());
        assertEquals(3L, stats.queueDepth("Lan").orElseThrow(), "from DbgPumps");
        assertTrue(stats.of("LanHello").isEmpty());

        live.close();
        assertTrue(live.isClosed());
        assertTrue(link.requests.contains("DbgWatch 0"), link.requests.toString());
        assertTrue(link.requests.contains("DbgBye"), link.requests.toString());
        assertTrue(link.closed);
    }
}
