package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class PageTransitionEventGateTest {

    @Test
    public void deliversImmediatelyWhenNotHolding() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        assertFalse(gate.offer("set"));
        assertFalse(gate.isHolding());
    }

    @Test
    public void holdsEventsUntilReleaseAndKeepsOrder() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        gate.hold();
        assertTrue(gate.offer("set"));
        assertTrue(gate.offer("appReady"));
        assertTrue(gate.offer("download"));

        final List<String> delivered = new ArrayList<>();
        gate.release(delivered::add);

        assertEquals(Arrays.asList("set", "appReady", "download"), delivered);
        assertFalse(gate.isHolding());
        assertFalse(gate.offer("later"));
    }

    @Test
    public void holdReportsOnlyTheCallThatStartedIt() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        assertTrue(gate.hold());
        assertFalse(gate.hold());
        gate.release((event) -> {});
        assertTrue(gate.hold());
    }

    @Test
    public void parkedPluginThreadWaitsUntilOpened() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        gate.hold();
        final boolean[] opened = new boolean[1];
        final Thread parked = new Thread(() -> opened[0] = gate.awaitPluginThreadRelease(10_000));
        parked.start();
        parked.join(200);
        assertTrue(parked.isAlive());
        gate.openPluginThread();
        parked.join(10_000);
        assertFalse(parked.isAlive());
        assertTrue(opened[0]);
        assertTrue("events stay held until release", gate.offer("set"));
    }

    @Test
    public void parkedPluginThreadGivesUpAfterTimeout() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        gate.hold();
        assertFalse(gate.awaitPluginThreadRelease(50));
        assertTrue(gate.isHolding());
    }

    @Test
    public void releaseAlsoOpensPluginThread() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        gate.hold();
        gate.release((event) -> {});
        assertTrue(gate.awaitPluginThreadRelease(0));
    }

    @Test
    public void awaitWithoutHoldDoesNotBlock() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        assertTrue(gate.awaitPluginThreadRelease(0));
    }

    @Test
    public void releaseWithoutHeldEventsDeliversNothing() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final List<String> delivered = new ArrayList<>();
        gate.release(delivered::add);
        assertEquals(Collections.emptyList(), delivered);
    }

    @Test
    public void heldEventsAreDeliveredOnlyOnce() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        gate.hold();
        gate.offer("set");
        final List<String> delivered = new ArrayList<>();
        gate.release(delivered::add);
        gate.release(delivered::add);
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void concurrentOfferDuringReleaseIsNotDeliveredBeforeHeldEvents() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        gate.hold();
        gate.offer("held");
        final List<String> delivered = Collections.synchronizedList(new ArrayList<>());
        final Thread[] other = new Thread[1];
        gate.release((event) -> {
            if (other[0] == null) {
                other[0] = new Thread(() -> {
                    if (!gate.offer("live")) {
                        delivered.add("live");
                    }
                });
                other[0].start();
            }
            delivered.add(event);
        });
        other[0].join();
        assertEquals(Arrays.asList("held", "live"), delivered);
    }
}
