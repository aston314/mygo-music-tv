package dev.aston.mygo.music.tv;

import org.junit.Test;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class UpdateRoutesTest {
    private static final String ORIGIN = "https://github.com/example/release";
    @Test public void recentRouteChangesOnlyPriorityAndDirectAlwaysLast() {
        String remembered = UpdatePolicy.BUILTIN_PROXIES[2];
        List<List<String>> groups = UpdateRoutes.batches(ORIGIN, null, remembered);
        assertEquals(Arrays.asList(remembered + ORIGIN), groups.get(0));
        assertEquals(Arrays.asList(ORIGIN), groups.get(groups.size()-1));
        List<String> flat = new ArrayList<>();
        for (List<String> group : groups) {
            assertTrue(group.size() <= 2); flat.addAll(group);
        }
        assertEquals(5, flat.size());
        assertEquals(new HashSet<>(Arrays.asList(UpdatePolicy.sources(ORIGIN, null))), new HashSet<>(flat));
        long now = 123456789L;
        assertEquals(remembered, UpdateRoutes.recent(remembered, now-1, now, null));
        assertEquals("", UpdateRoutes.recent(remembered, now+1, now, null));
        assertEquals("", UpdateRoutes.recent(remembered, now-UpdateRoutes.ROUTE_MEMORY_MS, now, null));
        assertEquals("", UpdateRoutes.recent("https://untrusted.test/", now-1, now, null));
        assertEquals("", UpdateRoutes.prefix(ORIGIN, ORIGIN));
    }
    @Test public void coldStartUsesTwoProxyPairsAndAnIndependentDirectRoute() {
        List<List<String>> groups = UpdateRoutes.batches(ORIGIN, null, "");
        assertEquals(3, groups.size());
        assertEquals(2, groups.get(0).size()); assertEquals(2, groups.get(1).size());
        assertEquals(Arrays.asList(ORIGIN), groups.get(2));
    }
    @Test public void savedCustomProxyOverridesMemoryAndEmptyMeansDirectOnly() {
        String custom = "https://custom.test:8443/prefix/";
        String remembered = UpdatePolicy.BUILTIN_PROXIES[1];
        List<List<String>> groups = UpdateRoutes.batches(ORIGIN, custom, remembered);
        assertEquals(Arrays.asList(custom + ORIGIN), groups.get(0));
        List<String> flat = new ArrayList<>();
        for (List<String> batch : groups) { assertTrue(batch.size() <= 2); flat.addAll(batch); }
        assertEquals(6, flat.size());
        assertEquals(6, new HashSet<>(flat).size());
        assertEquals(ORIGIN, flat.get(flat.size()-1));
        assertEquals(Arrays.asList(Arrays.asList(ORIGIN)), UpdateRoutes.batches(ORIGIN, "", remembered));
        assertEquals(custom, UpdateRoutes.recent(custom, 100L, 101L, custom));
        assertEquals("", UpdateRoutes.recent(custom, 100L, 101L, null));
        assertEquals("", UpdateRoutes.recent(remembered, 100L, 101L, ""));
        assertTrue(UpdateRoutes.directOrPreferred(ORIGIN, custom, remembered, custom + ORIGIN));
        assertFalse(UpdateRoutes.directOrPreferred(ORIGIN, custom, remembered, remembered + ORIGIN));
        assertTrue(UpdateRoutes.directOrPreferred(ORIGIN, null, remembered, remembered + ORIGIN));
        assertEquals(custom, UpdateRoutes.prefix(ORIGIN, custom + ORIGIN));
    }
    @Test public void aMiddleVerifiedRouteStopsBeforeDirectAndFailedBatchesReachDirect() throws Exception {
        UpdateTransport transport = new UpdateTransport("fixture");
        try {
            for (boolean allMirrorsFail : new boolean[]{false, true}) {
                List<String> observed = java.util.Collections.synchronizedList(new ArrayList<>());
                String winner = null;
                for (List<String> group : UpdateRoutes.batches(ORIGIN, null, "")) {
                    List<UpdateTransport.Result<String>> results = transport.batch(group, () -> {}, 1000, true, attempt -> {
                        observed.add(attempt.source);
                        if (!attempt.source.equals(ORIGIN) && (allMirrorsFail ||
                                !attempt.source.equals(UpdatePolicy.BUILTIN_PROXIES[2] + ORIGIN)))
                            throw new IOException("fixture stale/invalid body");
                        return "verified";
                    });
                    if (!results.isEmpty()) { winner = results.get(0).source; break; }
                }
                assertEquals(allMirrorsFail ? ORIGIN : UpdatePolicy.BUILTIN_PROXIES[2] + ORIGIN, winner);
                assertEquals(allMirrorsFail, observed.contains(ORIGIN));
                if (allMirrorsFail) assertEquals(5, observed.size());
            }
        } finally { transport.shutdown(); }
    }
    @Test public void realBodyProbeRejectsEmptyPartialAndNonApkAndNeverReadsWholePackage() throws Exception {
        byte[] valid = new byte[UpdateRoutes.PROBE_BYTES * 2];
        valid[0] = 'P'; valid[1] = 'K'; valid[2] = 3; valid[3] = 4;
        java.io.ByteArrayInputStream body = new java.io.ByteArrayInputStream(valid);
        UpdateRoutes.requireApkPrefix(body, valid.length);
        assertEquals(valid.length - UpdateRoutes.PROBE_BYTES, body.available());
        for (byte[] data : new byte[][]{new byte[0], Arrays.copyOf(valid, 4), new byte[UpdateRoutes.PROBE_BYTES]}) {
            try { UpdateRoutes.requireApkPrefix(new java.io.ByteArrayInputStream(data), valid.length); fail("invalid probe"); }
            catch (IOException expected) { }
        }
        UpdateRoutes.requireApkPrefix(new java.io.ByteArrayInputStream(Arrays.copyOf(valid, 4)), 4);
    }
    @Test public void lowSpeedThresholdNeedsFullWindowAndDoesNotRejectNormalTransfer() throws Exception {
        UpdateRoutes.SpeedWindow speed = new UpdateRoutes.SpeedWindow();
        speed.received(1, 100);
        speed.received(5, 10099);
        try { speed.received(6, 10100); fail("trickle accepted"); }
        catch (IOException expected) { }
        UpdateRoutes.SpeedWindow normal = new UpdateRoutes.SpeedWindow();
        normal.received(1, 100);
        normal.received(20*1024*10+1, 10100);
        normal.received(40*1024*10+1, 20100);
    }
    @Test public void pairedProbeAcceptsOnlyCompletedSuccessAndCancelsOtherWork() throws Exception {
        UpdateTransport transport = new UpdateTransport("fixture");
        CountDownLatch started = new CountDownLatch(2), loserWaiting = new CountDownLatch(1), loserEnded = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger(), max = new AtomicInteger();
        try {
            List<UpdateTransport.Result<String>> result = transport.batch(Arrays.asList("slow", "good"), () -> {}, 1000, true, attempt -> {
                int current = active.incrementAndGet(); max.updateAndGet(n -> Math.max(n,current));
                started.countDown();
                try {
                    assertTrue(started.await(1,TimeUnit.SECONDS));
                    if ("slow".equals(attempt.source)) {
                        try { loserWaiting.countDown(); Thread.sleep(5000); throw new IOException("expected cancellation"); }
                        finally { loserEnded.countDown(); }
                    }
                    assertTrue(loserWaiting.await(1, TimeUnit.SECONDS));
                    return "verified";
                } finally { active.decrementAndGet(); }
            });
            assertEquals(1, result.size());
            assertEquals("good", result.get(0).source);
            assertEquals("verified", result.get(0).value);
            assertEquals(2, max.get()); assertTrue(loserEnded.await(1,TimeUnit.SECONDS));
        } finally { transport.shutdown(); }
    }
    @Test public void failedRouteCannotBecomeWinningProbe() throws Exception {
        UpdateTransport transport = new UpdateTransport("fixture");
        try {
            List<UpdateTransport.Result<Boolean>> result = transport.batch(Arrays.asList("bad", "valid"), () -> {}, 1000, false, attempt -> {
                if ("bad".equals(attempt.source)) throw new IOException("bad body");
                return true;
            });
            assertEquals(1, result.size()); assertEquals("valid", result.get(0).source);
            assertTrue(transport.batch(Arrays.asList("bad1","bad2"), () -> {},1000,false,
                    attempt -> {throw new IOException("failed");}).isEmpty());
        } finally { transport.shutdown(); }
    }
}
