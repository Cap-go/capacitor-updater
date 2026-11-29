package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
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
        final long hold = gate.hold();
        assertTrue(gate.offer("set"));
        assertTrue(gate.offer("appReady"));
        assertTrue(gate.offer("download"));

        final List<String> delivered = new ArrayList<>();
        assertTrue(gate.release(hold, delivered::add));

        assertEquals(Arrays.asList("set", "appReady", "download"), delivered);
        assertFalse(gate.isHolding());
        assertFalse(gate.offer("later"));
    }

    @Test
    public void holdReportsOnlyTheCallThatStartedIt() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        assertNotEquals(PageTransitionEventGate.NO_HOLD, first);
        assertEquals(PageTransitionEventGate.NO_HOLD, gate.hold());
        assertEquals(first, gate.activeHold());
        assertTrue(gate.release(first, (event) -> {}));
        assertEquals(PageTransitionEventGate.NO_HOLD, gate.activeHold());
        final long second = gate.hold();
        assertNotEquals(PageTransitionEventGate.NO_HOLD, second);
        assertNotEquals(first, second);
    }

    @Test
    public void callerThatStartedNoHoldCannotReleaseTheActiveOne() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long owner = gate.hold();
        final long other = gate.hold();
        gate.offer("set");
        final List<String> delivered = new ArrayList<>();
        assertFalse(gate.release(other, delivered::add));
        assertTrue(gate.isHolding());
        assertTrue(gate.offer("appReady"));
        assertEquals(Collections.emptyList(), delivered);
        assertTrue(gate.release(owner, delivered::add));
        assertEquals(Arrays.asList("set", "appReady"), delivered);
    }

    @Test
    public void staleHoldIdCannotEndALaterHold() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        assertTrue(gate.release(first, (event) -> {}));
        final long second = gate.hold();
        assertFalse(gate.release(first, (event) -> {}));
        gate.openPluginThread(first);
        assertFalse("stale id must not open the later hold", gate.awaitPluginThreadRelease(0));
        assertTrue(gate.isHolding());
        assertTrue(gate.release(second, (event) -> {}));
    }

    @Test
    public void parkedPluginThreadWaitsUntilOpened() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long hold = gate.hold();
        final boolean[] opened = new boolean[1];
        final Thread parked = new Thread(() -> opened[0] = gate.awaitPluginThreadRelease(10_000));
        parked.start();
        parked.join(200);
        assertTrue(parked.isAlive());
        gate.openPluginThread(hold);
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
        final long hold = gate.hold();
        gate.release(hold, (event) -> {});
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
        assertFalse(gate.release(1L, delivered::add));
        assertEquals(Collections.emptyList(), delivered);
    }

    @Test
    public void heldEventsAreDeliveredOnlyOnce() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long hold = gate.hold();
        gate.offer("set");
        final List<String> delivered = new ArrayList<>();
        assertTrue(gate.release(hold, delivered::add));
        assertFalse(gate.release(hold, delivered::add));
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void concurrentOfferDuringReleaseIsNotDeliveredBeforeHeldEvents() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long hold = gate.hold();
        gate.offer("held");
        final List<String> delivered = Collections.synchronizedList(new ArrayList<>());
        final Thread[] other = new Thread[1];
        gate.release(hold, (event) -> {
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
