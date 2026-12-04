package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
    public void everyHoldGetsItsOwnId() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        assertNotEquals(PageTransitionEventGate.NO_HOLD, first);
        assertTrue(gate.release(first, (event) -> {}));
        assertEquals(PageTransitionEventGate.NO_HOLD, gate.activeHold());
        final long second = gate.hold();
        assertNotEquals(PageTransitionEventGate.NO_HOLD, second);
        assertNotEquals(first, second);
    }

    @Test
    public void overlappingReloadTakesOverAndOnlyItsPageEndsTheHold() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        gate.markDispatched(first);
        final long second = gate.hold();
        assertNotEquals(first, second);
        assertEquals(second, gate.activeHold());
        gate.offer("set");

        // The first reload's page starts before the second reload dispatched: keep holding.
        assertEquals(PageTransitionEventGate.NO_HOLD, gate.pageStarted());
        assertFalse("the first reload can no longer end the hold", gate.release(first, (event) -> {}));
        assertTrue(gate.isHolding());
        assertTrue(gate.offer("appReady"));

        gate.markDispatched(second);
        final List<String> delivered = new ArrayList<>();
        assertEquals(second, gate.pageStarted());
        assertTrue(gate.release(second, delivered::add));
        assertEquals(Arrays.asList("set", "appReady"), delivered);
        assertFalse(gate.isHolding());
    }

    @Test
    public void undispatchedTakeoverLeavesTheHoldToThePendingPage() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        gate.markDispatched(first);
        final long second = gate.hold();
        assertFalse(gate.releaseUndispatched(second, (event) -> {}));
        assertTrue("the first reload's page has not started yet", gate.isHolding());
        assertEquals(second, gate.pageStarted());
        assertTrue(gate.release(second, (event) -> {}));
        assertFalse(gate.isHolding());
    }

    @Test
    public void supersededReloadDispatchingAfterTakeoverKeepsTheHoldForItsPage() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        final long second = gate.hold();
        gate.markDispatched(first);
        gate.offer("set");
        final List<String> delivered = new ArrayList<>();
        assertFalse(gate.releaseUndispatched(second, delivered::add));
        assertTrue("the first reload's page is still on its way", gate.isHolding());
        assertTrue(delivered.isEmpty());
        assertFalse("its task stays parked", gate.awaitPluginThreadRelease(first, 50));
        assertEquals(second, gate.pageStarted());
        assertTrue(gate.release(second, delivered::add));
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void dispatchFromAnEndedHoldDoesNotKeepALaterHold() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        assertTrue(gate.release(first, (event) -> {}));
        final long second = gate.hold();
        gate.markDispatched(first);
        assertTrue("a marker from an ended hold must not keep this one", gate.releaseUndispatched(second, (event) -> {}));
        assertFalse(gate.isHolding());
    }

    @Test
    public void undispatchedReloadWithNothingPendingEndsTheHold() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long hold = gate.hold();
        gate.offer("set");
        final List<String> delivered = new ArrayList<>();
        assertTrue(gate.releaseUndispatched(hold, delivered::add));
        assertEquals(Collections.singletonList("set"), delivered);
        assertFalse(gate.isHolding());
    }

    @Test
    public void pageStartBeforeDispatchDoesNotEndTheHold() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long hold = gate.hold();
        assertEquals(PageTransitionEventGate.NO_HOLD, gate.pageStarted());
        assertTrue(gate.isHolding());
        gate.markDispatched(hold);
        assertEquals(hold, gate.pageStarted());
    }

    @Test
    public void staleHoldIdCannotEndALaterHold() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        assertTrue(gate.release(first, (event) -> {}));
        final long second = gate.hold();
        assertFalse(gate.release(first, (event) -> {}));
        assertFalse(gate.releaseUndispatched(first, (event) -> {}));
        gate.markDispatched(first);
        assertEquals("stale id must not mark the later hold dispatched", PageTransitionEventGate.NO_HOLD, gate.pageStarted());
        assertTrue(gate.isHolding());
        assertTrue(gate.release(second, (event) -> {}));
    }

    @Test
    public void lateTaskOfAnEndedHoldDoesNotWaitOnALaterHold() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        assertTrue(gate.releaseUndispatched(first, (event) -> {}));
        final long second = gate.hold();
        final long started = System.nanoTime();
        assertTrue(gate.awaitPluginThreadRelease(first, 5_000));
        assertTrue("must return at once", System.nanoTime() - started < 1_000_000_000L);
        assertFalse("the later hold still parks its own task", gate.awaitPluginThreadRelease(second, 50));
    }

    @Test
    public void takeoverKeepsTheFirstTaskParkedUntilAPageStarts() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        final boolean[] opened = new boolean[1];
        final Thread parked = new Thread(() -> opened[0] = gate.awaitPluginThreadRelease(first, 10_000));
        parked.start();
        gate.markDispatched(first);
        final long second = gate.hold();
        parked.join(200);
        assertTrue("the outgoing page of the first reload is still there", parked.isAlive());
        // The first reload's page starts before the second reload dispatched.
        assertEquals(PageTransitionEventGate.NO_HOLD, gate.pageStarted());
        parked.join(10_000);
        assertFalse(parked.isAlive());
        assertTrue(opened[0]);
        assertTrue("the hold stays until the second page starts", gate.isHolding());
        gate.markDispatched(second);
        assertEquals(second, gate.pageStarted());
    }

    @Test
    public void taskOfAStartedPageDoesNotParkAgainAfterATakeover() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold(10_000);
        gate.markDispatched(first);
        // The first page starts, then a newer reload takes over before the first task checks the gate.
        // A task that already waited sees the same state once the latch it waited on has opened.
        assertEquals(first, gate.pageStarted());
        final long second = gate.hold(10_000);
        final long started = System.nanoTime();
        assertTrue(gate.awaitPluginThreadRelease(first, 5_000));
        assertTrue("must not wait on the newer reload", System.nanoTime() - started < 1_000_000_000L);
        assertFalse("the newer reload still parks its own task", gate.awaitPluginThreadRelease(second, 100));
        gate.markDispatched(second);
        assertEquals(second, gate.pageStarted());
    }

    @Test
    public void startedPageOfATakenOverReloadDoesNotUnparkTheNewerReload() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold(10_000);
        gate.markDispatched(first);
        final long second = gate.hold(10_000);
        // The newer reload's task is queued behind the first one, so it only parks after the page start.
        final CountDownLatch firstOpened = new CountDownLatch(1);
        final Thread firstTask = new Thread(() -> {
            if (gate.awaitPluginThreadRelease(first, 10_000)) {
                firstOpened.countDown();
            }
        });
        firstTask.start();
        assertEquals(PageTransitionEventGate.NO_HOLD, gate.pageStarted());
        assertTrue("the first task opens well before the newer reload's deadline", firstOpened.await(2, TimeUnit.SECONDS));
        assertFalse("the newer reload still parks its own task", gate.awaitPluginThreadRelease(second, 100));
        final boolean[] opened = new boolean[1];
        final Thread secondTask = new Thread(() -> opened[0] = gate.awaitPluginThreadRelease(second, 10_000));
        secondTask.start();
        secondTask.join(200);
        assertTrue(secondTask.isAlive());
        gate.markDispatched(second);
        assertEquals(second, gate.pageStarted());
        secondTask.join(10_000);
        assertFalse(secondTask.isAlive());
        assertTrue(opened[0]);
    }

    @Test
    public void taskParkedBeforeAnEarlierPageStartKeepsWaitingForItsOwnPage() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold(10_000);
        gate.markDispatched(first);
        final long second = gate.hold(10_000);
        final boolean[] opened = new boolean[1];
        final CountDownLatch waiting = new CountDownLatch(1);
        final Thread secondTask = new Thread(() -> {
            waiting.countDown();
            opened[0] = gate.awaitPluginThreadRelease(second, 10_000);
        });
        secondTask.setDaemon(true);
        secondTask.start();
        assertTrue(waiting.await(5, TimeUnit.SECONDS));
        // The newer task is inside its latch wait, on the latch the earlier page start replaces.
        awaitThreadState(secondTask, Thread.State.TIMED_WAITING);
        assertEquals(PageTransitionEventGate.NO_HOLD, gate.pageStarted());
        secondTask.join(300);
        assertTrue("still parked until its own page starts", secondTask.isAlive());
        gate.markDispatched(second);
        assertEquals(second, gate.pageStarted());
        secondTask.join(10_000);
        assertFalse(secondTask.isAlive());
        assertTrue(opened[0]);
    }

    @Test
    public void offerOrDeliverDeliversWithoutAHoldAndHoldsDuringOne() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final List<String> delivered = new ArrayList<>();
        assertFalse(gate.offerOrDeliver("download", delivered::add));
        assertEquals(Collections.singletonList("download"), delivered);
        final long hold = gate.hold();
        assertTrue(gate.offerOrDeliver("set", delivered::add));
        assertEquals(Collections.singletonList("download"), delivered);
        gate.release(hold, delivered::add);
        assertEquals(Arrays.asList("download", "set"), delivered);
    }

    @Test
    public void holdWaitsForAnImmediateDeliveryInProgress() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final List<String> order = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch delivering = new CountDownLatch(1);
        final CountDownLatch finishDelivery = new CountDownLatch(1);
        final Thread producer = new Thread(() ->
            gate.offerOrDeliver("appReady", (event) -> {
                delivering.countDown();
                try {
                    finishDelivery.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                order.add("delivered " + event);
            })
        );
        producer.start();
        assertTrue(delivering.await(5, TimeUnit.SECONDS));
        final Thread reload = new Thread(() -> {
            gate.hold();
            order.add("hold");
        });
        reload.setDaemon(true);
        try {
            reload.start();
            // The reload has reached the gate and waits for the delivery that found no hold.
            awaitThreadState(reload, Thread.State.BLOCKED);
        } finally {
            finishDelivery.countDown();
        }
        reload.join(5_000);
        producer.join(5_000);
        assertFalse(reload.isAlive());
        assertEquals(Arrays.asList("delivered appReady", "hold"), order);
    }

    @Test
    public void parkedPluginThreadWaitsUntilPageStarts() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long hold = gate.hold();
        final boolean[] opened = new boolean[1];
        final Thread parked = new Thread(() -> opened[0] = gate.awaitPluginThreadRelease(hold, 10_000));
        parked.start();
        parked.join(200);
        assertTrue(parked.isAlive());
        gate.markDispatched(hold);
        assertEquals(hold, gate.pageStarted());
        parked.join(10_000);
        assertFalse(parked.isAlive());
        assertTrue(opened[0]);
        assertTrue("events stay held until release", gate.offer("set"));
    }

    @Test
    public void parkedPluginThreadGivesUpAfterTimeout() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long hold = gate.hold();
        assertFalse(gate.awaitPluginThreadRelease(hold, 50));
        assertTrue(gate.isHolding());
    }

    @Test
    public void releaseAlsoOpensPluginThread() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long hold = gate.hold();
        gate.release(hold, (event) -> {});
        assertTrue(gate.awaitPluginThreadRelease(hold, 0));
    }

    @Test
    public void awaitWithoutHoldDoesNotBlock() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        assertTrue(gate.awaitPluginThreadRelease(1L, 0));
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
                // A stuck offer must not keep the test JVM alive.
                other[0].setDaemon(true);
                other[0].start();
                // The offer has reached the gate and waits on its lock while the held event is
                // delivered. An offer that could complete here would be delivered first.
                awaitThreadState(other[0], Thread.State.BLOCKED);
            }
            delivered.add(event);
        });
        other[0].join(5_000);
        assertFalse("the concurrent offer finished", other[0].isAlive());
        assertEquals(Arrays.asList("held", "live"), delivered);
    }

    @Test
    public void takenOverTaskStaysParkedUntilTheNewerReloadDeadline() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold(10_000);
        final long second = gate.hold(10_000);
        final boolean[] opened = { false };
        final long[] waitedMs = { 0L };
        final CountDownLatch started = new CountDownLatch(1);
        final Thread parked = new Thread(() -> {
            final long start = System.nanoTime();
            started.countDown();
            // The first reload's own deadline is 50 ms, but the newer reload still holds.
            opened[0] = gate.awaitPluginThreadRelease(first, 50);
            waitedMs[0] = (System.nanoTime() - start) / 1_000_000L;
        });
        parked.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        Thread.sleep(300);
        assertTrue("still parked behind the newer hold", parked.isAlive());
        gate.markDispatched(second);
        assertEquals(second, gate.pageStarted());
        parked.join(5_000);
        assertTrue(opened[0]);
        assertTrue(waitedMs[0] >= 250);
    }

    @Test
    public void takenOverTaskTimesOutAtTheNewerReloadDeadline() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold(10_000);
        // Measured from before the newer deadline is armed, so a pause after hold() cannot shorten the wait.
        final long start = System.nanoTime();
        gate.hold(200);
        assertFalse(gate.awaitPluginThreadRelease(first, 10));
        final long waitedMs = (System.nanoTime() - start) / 1_000_000L;
        assertTrue("waited for the newer deadline: " + waitedMs, waitedMs >= 150);
    }

    @Test
    public void markDispatchedReportsAnEndedHold() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long hold = gate.hold();
        gate.release(hold, (event) -> {});
        assertFalse("the caller must hold again before loading", gate.markDispatched(hold));
        final long next = gate.hold();
        assertFalse("an id from an ended hold is not recorded in a later hold", gate.markDispatched(hold));
        assertTrue(gate.markDispatched(next));
        assertEquals(next, gate.pageStarted());
    }

    @Test
    public void startedPageOfATakenOverReloadDoesNotKeepTheHoldOpen() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold();
        gate.markDispatched(first);
        assertEquals(first, gate.pageStarted());
        // A newer reload takes over before the first page's release ran, then fails to dispatch.
        final long second = gate.hold();
        final List<String> delivered = new ArrayList<>();
        assertTrue(gate.offer("set"));
        assertTrue("no other page is on its way", gate.releaseUndispatched(second, delivered::add));
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void takenOverDispatchAfterANewerPageStartHoldsAgain() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold(10_000);
        final long second = gate.hold(10_000);
        gate.markDispatched(second);
        // The newer reload's page starts before the first reload's queued dispatch runs.
        assertEquals(second, gate.pageStarted());
        assertFalse("a load after a newer page start must hold again", gate.markDispatched(first));
        final long again = gate.hold(10_000);
        assertTrue(gate.markDispatched(again));
        final List<String> delivered = new ArrayList<>();
        assertTrue(gate.offer("set"));
        // The newer page's cleanup can no longer end the hold while the later load is on its way.
        assertFalse(gate.release(second, delivered::add));
        assertTrue(gate.isHolding());
        assertTrue(delivered.isEmpty());
        assertEquals(again, gate.pageStarted());
        assertTrue(gate.release(again, delivered::add));
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void takenOverDispatchBeforeAnyLaterPageStartKeepsTheHoldForItsPage() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold(10_000);
        final long second = gate.hold(10_000);
        assertTrue("no page started since the takeover", gate.markDispatched(first));
        gate.markDispatched(second);
        assertEquals(second, gate.pageStarted());
    }

    @Test
    public void takenOverReloadThatGivesUpStopsParkingSoTheNewerReloadCanDispatch() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold(10_000);
        final boolean[] opened = new boolean[1];
        final Thread firstTask = new Thread(() -> opened[0] = gate.awaitPluginThreadRelease(first, 10_000));
        firstTask.setDaemon(true);
        firstTask.start();
        awaitThreadState(firstTask, Thread.State.TIMED_WAITING);
        final long second = gate.hold(10_000);
        assertTrue(gate.offer("set"));

        assertFalse("the newer reload keeps the hold", gate.releaseUndispatched(first, (event) -> {}));
        firstTask.join(5_000);
        assertFalse("the task of the reload that gave up no longer parks", firstTask.isAlive());
        assertTrue(opened[0]);
        assertEquals(second, gate.activeHold());
        assertFalse("the newer reload's task still parks", gate.awaitPluginThreadRelease(second, 100));

        final List<String> delivered = new ArrayList<>();
        gate.markDispatched(second);
        assertEquals(second, gate.pageStarted());
        assertTrue(gate.release(second, delivered::add));
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void taskOfATakenOverReloadThatGaveUpDoesNotParkWhenItRunsLater() {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold(10_000);
        final long second = gate.hold(10_000);
        assertFalse(gate.releaseUndispatched(first, (event) -> {}));
        final long started = System.nanoTime();
        assertTrue(gate.awaitPluginThreadRelease(first, 5_000));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1_000);
        assertEquals(second, gate.activeHold());
    }

    @Test
    public void taskOfATakenOverReloadThatGaveUpKeepsParkingWhileADispatchedPageIsOnItsWay() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long first = gate.hold(10_000);
        final long second = gate.hold(10_000);
        assertTrue(gate.markDispatched(second));
        final boolean[] opened = new boolean[1];
        final Thread firstTask = new Thread(() -> opened[0] = gate.awaitPluginThreadRelease(first, 10_000));
        firstTask.setDaemon(true);
        firstTask.start();
        awaitThreadState(firstTask, Thread.State.TIMED_WAITING);

        assertFalse(gate.releaseUndispatched(first, (event) -> {}));
        firstTask.join(200);
        assertTrue("the task keeps protecting the dispatched reload's outgoing page", firstTask.isAlive());

        assertEquals(second, gate.pageStarted());
        firstTask.join(5_000);
        assertFalse(firstTask.isAlive());
        assertTrue(opened[0]);
    }

    @Test
    public void taskOfATakenOverReloadThatGaveUpKeepsParkingWhileATakenOverPageIsOnItsWay() throws Exception {
        final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>();
        final long dispatched = gate.hold(10_000);
        assertTrue(gate.markDispatched(dispatched));
        final long cancelled = gate.hold(10_000);
        final long latest = gate.hold(10_000);
        final boolean[] opened = new boolean[1];
        final Thread cancelledTask = new Thread(() -> opened[0] = gate.awaitPluginThreadRelease(cancelled, 10_000));
        cancelledTask.setDaemon(true);
        cancelledTask.start();
        awaitThreadState(cancelledTask, Thread.State.TIMED_WAITING);

        assertFalse(gate.releaseUndispatched(cancelled, (event) -> {}));
        cancelledTask.join(200);
        assertTrue("the task keeps protecting the taken-over reload's outgoing page", cancelledTask.isAlive());

        assertEquals("the taken-over page does not end the hold", PageTransitionEventGate.NO_HOLD, gate.pageStarted());
        cancelledTask.join(5_000);
        assertFalse(cancelledTask.isAlive());
        assertTrue(opened[0]);
        assertEquals(latest, gate.activeHold());
    }

    /** Waits up to 5 s for {@code thread} to reach {@code state}, failing the test otherwise. */
    private static void awaitThreadState(final Thread thread, final Thread.State state) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != state) {
            assertTrue("thread did not reach " + state + ", it is " + thread.getState(), System.nanoTime() < deadline);
            Thread.onSpinWait();
        }
    }
}
