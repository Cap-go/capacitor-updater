package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.junit.Test;

/**
 * A task that must stay parked is checked on the test thread with a short deadline: it returns
 * false only when it stayed parked until then. A thread is used only to show that a parked task
 * wakes up, after it reached the gate's single wait (TIMED_WAITING).
 */
public class PageTransitionEventGateTest {

    private static final long LONG_MS = 10_000;
    private static final long SHORT_MS = 100;

    // Runs in real time unless a test freezes it for its setup.
    private final PausableClock clock = new PausableClock();
    private final PageTransitionEventGate<String> gate = new PageTransitionEventGate<>(clock);
    private final List<String> delivered = Collections.synchronizedList(new ArrayList<>());
    private final Consumer<String> deliver = delivered::add;

    @Test
    public void deliversAtOnceWithoutAHold() {
        assertFalse(gate.offerOrDeliver("download", deliver));
        assertFalse(gate.offerReplayOrDeliver("noNeedUpdate", deliver));
        assertEquals(Arrays.asList("download", "noNeedUpdate"), delivered);
        assertFalse(gate.isHolding());
        assertFalse("a page start without a hold needs no cleanup", gate.pageStarted());
    }

    @Test
    public void holdEndsAfterDispatchPageStartAndCleanupInOrder() {
        final long reload = gate.hold(LONG_MS);
        assertTrue(gate.offerOrDeliver("set", deliver));
        assertTrue(gate.offerOrDeliver("appReady", deliver));
        assertTrue(dispatch(reload));
        assertTrue(gate.pageStarted());
        assertTrue("events wait for the page start cleanup", gate.isHolding());
        assertTrue(delivered.isEmpty());

        gate.cleanupDone(deliver);
        assertFalse(gate.isHolding());
        assertEquals(Arrays.asList("set", "appReady"), delivered);
        assertFalse(gate.offerOrDeliver("download", deliver));
        assertEquals(Arrays.asList("set", "appReady", "download"), delivered);
    }

    @Test
    public void replayedRetainedEventsGoOutBeforeEventsEmittedDuringTheHold() {
        final long reload = gate.hold(LONG_MS);
        assertTrue(gate.offerOrDeliver("appReady", deliver));
        assertTrue(gate.offerReplayOrDeliver("noNeedUpdate", deliver));
        assertTrue(gate.offerOrDeliver("download", deliver));
        assertTrue(gate.offerReplayOrDeliver("updateAvailable", deliver));
        assertTrue(dispatch(reload));
        pageStartsAndItsCleanupRuns();
        assertEquals(Arrays.asList("noNeedUpdate", "updateAvailable", "appReady", "download"), delivered);
    }

    @Test
    public void pageStartBeforeTheDispatchDoesNotEndTheHold() {
        final long reload = gate.hold(SHORT_MS);
        assertTrue(gate.pageStarted());
        gate.cleanupDone(deliver);
        assertTrue(gate.isHolding());
        assertFalse("the pending reload's task still parks", gate.awaitPluginThreadRelease(reload, deliver));
    }

    @Test
    public void parkedTaskWakesWhenItsPageStarts() throws Exception {
        final long reload = gate.hold(LONG_MS);
        final ParkedTask task = ParkedTask.start(gate, reload, deliver);
        assertTrue(dispatch(reload));
        assertTrue(gate.pageStarted());
        assertTrue("released by the page start, not the deadline", task.result());
    }

    @Test
    public void taskOfADispatchedLoadParksUntilAPageStarts() {
        clock.freeze();
        final long reload = gate.hold(SHORT_MS);
        assertTrue(dispatch(reload));
        clock.resume();
        assertFalse(gate.awaitPluginThreadRelease(reload, deliver));
    }

    @Test
    public void loadIsOnItsWayFromItsDispatchUntilAPageStarts() {
        final long reload = gate.hold(LONG_MS);
        assertFalse(gate.isLoadOnItsWay());
        assertTrue(dispatch(reload));
        assertTrue(gate.isLoadOnItsWay());
        assertTrue(gate.pageStarted());
        assertFalse(gate.isLoadOnItsWay());
    }

    @Test
    public void deadlineEndsTheHoldAndALateDispatchLoadsUnheld() {
        final long reload = gate.hold(SHORT_MS);
        assertTrue(gate.offerOrDeliver("set", deliver));
        assertFalse(gate.awaitPluginThreadRelease(reload, deliver));
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
        // The reload still loads, without the hold: its events already went out.
        assertEquals(PageTransitionEventGate.Admission.UNHELD, gate.admitDispatch(reload, deliver));
        assertFalse(gate.isHolding());
    }

    @Test
    public void unheldLoadKeepsThePlaceOnItsWayUntilItsOwnPageStarts() {
        final AtomicLong now = new AtomicLong(0L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final long first = clocked.hold(SHORT_MS);
        final long second = clocked.hold(LONG_MS);
        // The first hold expired before its dispatch ran: it loads without the hold.
        now.set(TimeUnit.MILLISECONDS.toNanos(SHORT_MS));
        assertEquals(PageTransitionEventGate.Release.DEADLINE, clocked.awaitRelease(first, deliver));
        assertEquals(PageTransitionEventGate.Admission.UNHELD, clocked.admitDispatch(first, deliver));
        clocked.navigationStarted(first);
        // The clock stays put from here: only a page start can free the place.
        assertTrue(clocked.isLoadOnItsWay());
        assertTrue(clocked.offerOrDeliver("set", deliver));
        assertEquals(
            "the second load waits for the first page",
            PageTransitionEventGate.Admission.WAIT,
            clocked.admitDispatch(second, deliver)
        );
        // That page start is the first load's: the second reload's hold goes on.
        assertTrue(clocked.pageStarted());
        clocked.cleanupDone(deliver);
        assertFalse(clocked.isLoadOnItsWay());
        assertTrue("the second reload has not loaded yet", clocked.isHolding());
        assertTrue(delivered.isEmpty());
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(second, deliver));
        clocked.navigationStarted(second);
        assertTrue(clocked.pageStarted());
        clocked.cleanupDone(deliver);
        assertFalse(clocked.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void heldLoadWhosePageNeverStartsFreesThePlaceWithoutItsParkedTask() {
        final AtomicLong now = new AtomicLong(0L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final long stuck = clocked.hold(1_000);
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(stuck, deliver));
        clocked.navigationStarted(stuck);
        assertTrue(clocked.offerOrDeliver("set", deliver));
        // Its barrier task is still queued behind a busy plugin thread: awaitRelease never runs.
        final long later = clocked.hold(1_000);
        now.set(TimeUnit.MILLISECONDS.toNanos(999));
        assertTrue(clocked.isLoadOnItsWay());
        assertEquals(PageTransitionEventGate.Admission.WAIT, clocked.admitDispatch(later, deliver));
        now.set(TimeUnit.MILLISECONDS.toNanos(1_000));
        assertFalse("past its page deadline it is not on its way", clocked.isLoadOnItsWay());
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(later, deliver));
        assertTrue("the later reload's hold keeps the events", clocked.isHolding());
        assertTrue(delivered.isEmpty());
        clocked.navigationStarted(later);
        assertTrue(clocked.pageStarted());
        clocked.cleanupDone(deliver);
        assertFalse(clocked.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
        assertEquals(
            "the stuck task, once it runs, does not park",
            PageTransitionEventGate.Release.RELEASED,
            clocked.awaitRelease(stuck, deliver)
        );
    }

    @Test
    public void unheldLoadWhoseDispatchFailsFreesThePlace() {
        final long reload = gate.hold(0);
        assertEquals(PageTransitionEventGate.Admission.UNHELD, gate.admitDispatch(reload, deliver));
        assertTrue(gate.isLoadOnItsWay());
        gate.dispatchFailed(reload, deliver);
        assertFalse(gate.isLoadOnItsWay());
    }

    @Test
    public void unheldLoadWhosePageNeverStartsFreesThePlaceAtItsDeadline() {
        final AtomicLong now = new AtomicLong(0L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final long first = clocked.hold(1_000);
        clocked.releaseUndispatched(first, deliver);
        assertEquals(PageTransitionEventGate.Admission.UNHELD, clocked.admitDispatch(first, deliver));
        clocked.navigationStarted(first);
        final long second = clocked.hold(1_000);
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(999));
        assertEquals(PageTransitionEventGate.Admission.WAIT, clocked.admitDispatch(second, deliver));
        // No task parks for the unheld load: its deadline is checked when the place is asked for.
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(1));
        assertFalse(clocked.isLoadOnItsWay());
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(second, deliver));
    }

    @Test
    public void deadlineOfADispatchedLoadEndsTheHoldWhenItsPageNeverStarts() {
        clock.freeze();
        final long reload = gate.hold(SHORT_MS);
        assertTrue(dispatch(reload));
        // Queued before the deadline whatever the test thread's pace: only the waiter may end the load.
        assertTrue(gate.offerOrDeliver("set", deliver));
        clock.advance(TimeUnit.MILLISECONDS.toNanos(SHORT_MS));
        assertFalse(gate.awaitPluginThreadRelease(reload, deliver));
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void dispatchThatFailsBeforeItsNavigationEndsTheHold() throws Exception {
        final long reload = gate.hold(LONG_MS);
        final ParkedTask task = ParkedTask.start(gate, reload, deliver);
        assertTrue(gate.markDispatched(reload));
        assertTrue(gate.offerOrDeliver("set", deliver));
        gate.dispatchFailed(reload, deliver);
        assertTrue("released by the failed dispatch, not the deadline", task.result());
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void deadlineDoesNotEndALoadWhileItsDispatchRuns() throws Exception {
        final long timeoutMs = 2_000;
        // The clock only moves when the test moves it, so no pause of a thread can expire a deadline.
        clock.freeze();
        final long reload = gate.hold(timeoutMs);
        assertTrue(gate.markDispatched(reload));
        assertTrue(gate.offerOrDeliver("set", deliver));
        final boolean[] result = new boolean[1];
        final Thread task = daemon(() -> result[0] = gate.awaitPluginThreadRelease(reload, deliver));
        task.start();
        // Only the wait on a DISPATCHING load is untimed: the task is in it.
        awaitThreadState(task, Thread.State.WAITING);
        // The main thread stalls between the mark and loadUrl until well past the deadline.
        clock.advance(TimeUnit.MILLISECONDS.toNanos(timeoutMs + 500));
        // The task checks the gate again with the deadline long gone, and goes back to waiting.
        wakeWithoutChangeAndAwaitRecheck(task);
        assertTrue("the hold outlived the deadline while the dispatch ran", gate.isHolding());
        assertEquals(Thread.State.WAITING, task.getState());
        gate.navigationStarted(reload);
        pageStartsAndItsCleanupRuns();
        joinOrFail(task);
        assertTrue("released by the page start, not the deadline", result[0]);
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void overlappedTaskStaysParkedPastItsDeadlineUntilTheLoadOnItsWayEnds() throws Exception {
        clock.freeze();
        final long first = gate.hold(SHORT_MS);
        final long second = gate.hold(LONG_MS);
        assertTrue(gate.markDispatched(second));
        final boolean[] result = { true };
        final Thread task = daemon(() -> result[0] = gate.awaitPluginThreadRelease(first, deliver));
        task.start();
        // In the untimed wait on the second load's dispatch.
        awaitThreadState(task, Thread.State.WAITING);
        // The second dispatch stalls before loadUrl, well past the first task's deadline.
        clock.advance(TimeUnit.MILLISECONDS.toNanos(5 * SHORT_MS));
        wakeWithoutChangeAndAwaitRecheck(task);
        assertTrue(gate.isLoadOnItsWay());
        assertEquals(Thread.State.WAITING, task.getState());
        gate.navigationStarted(second);
        // Now in the timed wait on the second load's page start, its own deadline long gone.
        awaitThreadState(task, Thread.State.TIMED_WAITING);
        clock.advance(TimeUnit.MILLISECONDS.toNanos(5 * SHORT_MS));
        // It checks again with its own deadline long gone, and waits again for the second page.
        wakeWithoutChangeAndAwaitRecheck(task, Thread.State.TIMED_WAITING);
        assertTrue(gate.isLoadOnItsWay());
        assertEquals("it waits for the second page", Thread.State.TIMED_WAITING, task.getState());
        pageStartsAndItsCleanupRuns();
        joinOrFail(task);
        assertFalse("its own deadline had passed once the second page started", result[0]);
        assertFalse(gate.isHolding());
    }

    @Test
    public void deadlineOfTheLoadOnItsWayBoundsAnOverlappedTask() throws Exception {
        final long secondTimeoutMs = 1_000;
        clock.freeze();
        final long first = gate.hold(LONG_MS);
        final long second = gate.hold(secondTimeoutMs);
        assertTrue(dispatch(second));
        final ParkedTask task = ParkedTask.start(gate, first, deliver);
        // Its own load is cancelled; it keeps parking on the second load, whose page never starts.
        gate.releaseUndispatched(first, deliver);
        assertTrue(gate.offerOrDeliver("set", deliver));
        // Taken before the clock runs again, so it is a lower bound of the second load's deadline.
        final long secondDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(secondTimeoutMs);
        clock.resume();
        // No dispatch and no page start from here: only the parked task can end the second load.
        assertTrue("released once it ended the second load", task.result());
        assertTrue("it left before the second load's deadline", System.nanoTime() >= secondDeadline);
        assertFalse(gate.isLoadOnItsWay());
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void pendingDeadlinePausesWhileItsReloadWaitsBehindAnotherLoad() throws Exception {
        // The clock only moves when the test moves it, so no pause of a thread can expire a deadline.
        clock.freeze();
        final long first = gate.hold(LONG_MS);
        assertTrue(dispatch(first));
        final long queuedTimeoutMs = 1_000;
        final long queued = gate.hold(queuedTimeoutMs);
        // Its barrier parks on a dedicated thread behind the first load.
        final ParkedTask task = ParkedTask.start(gate, queued, deliver);
        // The first page starts well after the queued load's deadline from its hold (within its cap).
        clock.advance(TimeUnit.MILLISECONDS.toNanos(queuedTimeoutMs + 500));
        pageStartsAndItsCleanupRuns();
        // The task woke on that page start; a deadline that kept running would end its load now.
        assertTrue("the queued load was still pending and could dispatch", dispatch(queued));
        pageStartsAndItsCleanupRuns();
        assertTrue("released by its own page start, not its deadline", task.result());
        assertFalse(gate.isHolding());
    }

    @Test
    public void queuedTaskThatFirstWaitsAfterTheEarlierPageStartedStillGetsATimeout() throws Exception {
        // The clock only moves when the test moves it, so no pause of a thread can expire a deadline.
        clock.freeze();
        final long first = gate.hold(LONG_MS);
        assertTrue(dispatch(first));
        final long queuedTimeoutMs = 500;
        final long queued = gate.hold(queuedTimeoutMs);
        // No task waits yet: the queued barrier is still behind other plugin calls.
        clock.advance(TimeUnit.MILLISECONDS.toNanos((3 * queuedTimeoutMs) / 2));
        pageStartsAndItsCleanupRuns();
        // Its barrier only runs now, past the deadline from its hold, and must not end its load.
        final ParkedTask task = ParkedTask.start(gate, queued, deliver);
        assertTrue("the queued load is still pending and can dispatch", dispatch(queued));
        pageStartsAndItsCleanupRuns();
        assertTrue("released by its own page start", task.result());
        assertFalse(gate.isHolding());
    }

    @Test
    public void pausedPendingDeadlineIsCapped() {
        final AtomicLong now = new AtomicLong(0L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final long first = clocked.hold(LONG_MS);
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(first, deliver));
        clocked.navigationStarted(first);
        final long queued = clocked.hold(1_000);
        // The cap is three one-second timeouts (fixed values, not the production constant): the first
        // page starts at 2.5 s, half a timeout before the queued load's cap.
        now.set(TimeUnit.MILLISECONDS.toNanos(2_500));
        assertTrue(clocked.pageStarted());
        clocked.cleanupDone(deliver);
        // A full timeout from the page start would run past the cap: it ends at the cap (3 s) instead.
        now.set(TimeUnit.SECONDS.toNanos(3));
        assertEquals(
            "it ended at its cap and loads unheld",
            PageTransitionEventGate.Admission.UNHELD,
            clocked.admitDispatch(queued, deliver)
        );
        assertFalse(clocked.isHolding());
    }

    @Test
    public void refreshedDeadlineIsComparedAcrossAClockWrap() {
        final long ms = TimeUnit.MILLISECONDS.toNanos(1);
        // The queued hold starts 2.5 ms before nanoTime wraps: its cap wraps, its first deadline does not.
        final long holdAt = Long.MAX_VALUE - (5 * ms) / 2;
        final AtomicLong now = new AtomicLong(holdAt);
        final PageTransitionEventGate<String> wrapClocked = new PageTransitionEventGate<>(now::get);
        final long first = wrapClocked.hold(LONG_MS);
        assertEquals(PageTransitionEventGate.Admission.HELD, wrapClocked.admitDispatch(first, deliver));
        wrapClocked.navigationStarted(first);
        final long queued = wrapClocked.hold(1);
        // The earlier page starts 0.5 ms in: the queued load gets one timeout from then, 1.5 ms in.
        now.set(holdAt + ms / 2);
        assertTrue(wrapClocked.pageStarted());
        wrapClocked.cleanupDone(deliver);
        now.set(holdAt + 2 * ms);
        assertEquals(
            "its refreshed deadline passed; it was not stretched to the wrapped cap",
            PageTransitionEventGate.Admission.UNHELD,
            wrapClocked.admitDispatch(queued, deliver)
        );
        // A separate gate instance: before the refreshed deadline, admission stays HELD at 1.25 ms in.
        final AtomicLong heldNow = new AtomicLong(holdAt);
        final PageTransitionEventGate<String> heldClocked = new PageTransitionEventGate<>(heldNow::get);
        final long heldFirst = heldClocked.hold(LONG_MS);
        assertEquals(PageTransitionEventGate.Admission.HELD, heldClocked.admitDispatch(heldFirst, deliver));
        heldClocked.navigationStarted(heldFirst);
        final long heldQueued = heldClocked.hold(1);
        heldNow.set(holdAt + ms / 2);
        assertTrue(heldClocked.pageStarted());
        heldClocked.cleanupDone(deliver);
        heldNow.set(holdAt + (5 * ms) / 4);
        assertEquals(PageTransitionEventGate.Admission.HELD, heldClocked.admitDispatch(heldQueued, deliver));
    }

    @Test
    public void pausedPendingDeadlineStillHoldsBeforeItsCap() {
        final AtomicLong now = new AtomicLong(0L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final long first = clocked.hold(LONG_MS);
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(first, deliver));
        clocked.navigationStarted(first);
        final long queued = clocked.hold(1_000);
        // Fixed values for a three-timeout cap: the earlier page starts at 2.5 s, the cap is 3 s.
        now.set(TimeUnit.MILLISECONDS.toNanos(2_500));
        assertTrue(clocked.pageStarted());
        clocked.cleanupDone(deliver);
        now.set(TimeUnit.SECONDS.toNanos(3) - 1);
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(queued, deliver));
    }

    @Test
    public void barrierDispatchRefreshesPendingDeadlineWithinCap() {
        final AtomicLong now = new AtomicLong(0L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final long queued = clocked.hold(1_000);
        now.set(TimeUnit.MILLISECONDS.toNanos(2_500));
        assertTrue(clocked.refreshPendingDeadlineBeforeBarrierDispatch(queued, deliver));
        now.set(TimeUnit.SECONDS.toNanos(3) - 1);
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(queued, deliver));
    }

    @Test
    public void barrierDispatchFailsWhenPendingCapPassed() {
        final AtomicLong now = new AtomicLong(0L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final long queued = clocked.hold(1_000);
        now.set(TimeUnit.SECONDS.toNanos(3));
        assertFalse(clocked.refreshPendingDeadlineBeforeBarrierDispatch(queued, deliver));
        assertFalse(clocked.isHolding());
        assertEquals(PageTransitionEventGate.Admission.UNHELD, clocked.admitDispatch(queued, deliver));
    }

    @Test
    public void interruptDoesNotEndADispatchedLoad() throws Exception {
        // Frozen until the page start, so only the interrupt or the page start can end the wait.
        clock.freeze();
        final long reload = gate.hold(LONG_MS);
        assertTrue(dispatch(reload));
        final boolean[] result = new boolean[2];
        final Thread task = daemon(() -> {
            Thread.currentThread().interrupt();
            result[0] = gate.awaitPluginThreadRelease(reload, deliver);
            result[1] = Thread.currentThread().isInterrupted();
        });
        task.start();
        // The interrupt was pending when it entered, so this is its wait after taking it.
        awaitThreadState(task, Thread.State.TIMED_WAITING);
        pageStartsAndItsCleanupRuns();
        joinOrFail(task);
        assertTrue("released by the page start", result[0]);
        assertTrue("the interrupt is kept", result[1]);
        assertFalse(gate.isHolding());
    }

    @Test
    public void zeroTimeoutLoadIsAdmittedUnheldAndReleasesItsEvents() {
        final long reload = gate.hold(0);
        assertTrue(gate.offerOrDeliver("set", deliver));
        // Its deadline has already passed: it loads without the hold.
        assertEquals(PageTransitionEventGate.Admission.UNHELD, gate.admitDispatch(reload, deliver));
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
        // It takes the place on its way while its dispatch runs; with a zero timeout its page
        // deadline frees that place as soon as the navigation starts.
        assertTrue(gate.isLoadOnItsWay());
        gate.navigationStarted(reload);
        assertFalse(gate.isLoadOnItsWay());
    }

    @Test
    public void queuedLoadPastItsCappedDeadlineIsAdmittedUnheldNotLeftPending() throws Exception {
        clock.freeze();
        final long first = gate.hold(LONG_MS);
        assertTrue(dispatch(first));
        final long queued = gate.hold(SHORT_MS);
        assertTrue(gate.offerOrDeliver("set", deliver));
        // The first page starts past the queued load's cap, and no barrier ran in between.
        clock.advance(TimeUnit.MILLISECONDS.toNanos(PageTransitionEventGate.PENDING_MAX_TIMEOUTS * SHORT_MS + 100));
        pageStartsAndItsCleanupRuns();
        assertTrue("its expiry was not processed yet", gate.isHolding());
        // Its dispatch runs first: it still loads, without the hold, and the held events go out.
        assertEquals(PageTransitionEventGate.Admission.UNHELD, gate.admitDispatch(queued, deliver));
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
        // Its unheld navigation is on its way; once its page starts, its late barrier does not park.
        gate.navigationStarted(queued);
        assertFalse("no hold, so no cleanup", gate.pageStarted());
        assertTrue("its late barrier does not park", gate.awaitPluginThreadRelease(queued, deliver));
    }

    @Test
    public void lateBarrierOfAGoneHoldParksWhileAnotherLoadIsOnItsWay() throws Exception {
        final long cancelled = gate.hold(LONG_MS);
        gate.releaseUndispatched(cancelled, deliver);
        assertFalse("its hold is gone", gate.isHolding());
        final long navigating = gate.hold(LONG_MS);
        assertTrue(dispatch(navigating));
        // The cancelled reload's barrier only runs now, during the other reload's navigation.
        final ParkedTask task = ParkedTask.start(gate, cancelled, deliver);
        assertTrue(gate.pageStarted());
        assertTrue("released by that page start", task.result());
    }

    @Test
    public void lateBarrierOfAGoneHoldDoesNotWaitForALoadThatIsOnlyPending() {
        final long cancelled = gate.hold(LONG_MS);
        gate.releaseUndispatched(cancelled, deliver);
        final long pending = gate.hold(LONG_MS);
        assertTrue("it lets the pending reload's own barrier run", gate.awaitPluginThreadRelease(cancelled, deliver));
        assertTrue(gate.isHolding());
        assertTrue(dispatch(pending));
    }

    @Test
    public void lateBarrierReportsTheDeadlineOfItsOwnUnheldNavigation() {
        final AtomicLong now = new AtomicLong(0L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final long reload = clocked.hold(1_000);
        // Its hold expired before its dispatch ran: it loads unheld, and its barrier runs late.
        now.set(TimeUnit.MILLISECONDS.toNanos(1_000));
        assertEquals(PageTransitionEventGate.Admission.UNHELD, clocked.admitDispatch(reload, deliver));
        clocked.navigationStarted(reload);
        // Its page never starts.
        now.set(TimeUnit.MILLISECONDS.toNanos(2_000));
        assertEquals(PageTransitionEventGate.Release.DEADLINE, clocked.awaitRelease(reload, deliver));
        assertFalse(clocked.isLoadOnItsWay());
    }

    @Test
    public void lateBarrierDoesNotReportTheDeadlineOfAnotherReloadsNavigation() {
        final AtomicLong now = new AtomicLong(0L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final long cancelled = clocked.hold(1_000);
        clocked.releaseUndispatched(cancelled, deliver);
        final long other = clocked.hold(1_000);
        now.set(TimeUnit.MILLISECONDS.toNanos(1_000));
        assertEquals(PageTransitionEventGate.Admission.UNHELD, clocked.admitDispatch(other, deliver));
        clocked.navigationStarted(other);
        now.set(TimeUnit.MILLISECONDS.toNanos(2_000));
        assertEquals(PageTransitionEventGate.Release.RELEASED, clocked.awaitRelease(cancelled, deliver));
        assertFalse(clocked.isLoadOnItsWay());
    }

    @Test
    public void gateRecordsWhenTheLoadOnItsWayEnded() {
        final AtomicLong now = new AtomicLong(0L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final long reload = clocked.hold(LONG_MS);
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(reload, deliver));
        clocked.navigationStarted(reload);
        now.set(TimeUnit.MILLISECONDS.toNanos(9_990));
        assertTrue(clocked.pageStarted());
        now.set(TimeUnit.MILLISECONDS.toNanos(10_050));
        assertEquals("its page start, not a later read", TimeUnit.MILLISECONDS.toNanos(9_990), clocked.lastLoadEndedNanos());
        final long failed = clocked.hold(LONG_MS);
        clocked.cleanupDone(deliver);
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(failed, deliver));
        now.set(TimeUnit.MILLISECONDS.toNanos(10_100));
        clocked.dispatchFailed(failed, deliver);
        assertEquals(TimeUnit.MILLISECONDS.toNanos(10_100), clocked.lastLoadEndedNanos());
    }

    @Test
    public void dispatchWaitsOnlyWhileAnotherLoadIsOnItsWay() {
        final long first = gate.hold(LONG_MS);
        assertTrue(dispatch(first));
        final long second = gate.hold(LONG_MS);
        assertEquals(PageTransitionEventGate.Admission.WAIT, gate.admitDispatch(second, deliver));
        pageStartsAndItsCleanupRuns();
        assertEquals(PageTransitionEventGate.Admission.HELD, gate.admitDispatch(second, deliver));
    }

    @Test
    public void releaseOutcomeTellsADeadlineFromAnInterrupt() {
        final long missed = gate.hold(SHORT_MS);
        assertEquals(PageTransitionEventGate.Release.DEADLINE, gate.awaitRelease(missed, deliver));
        final long interrupted = gate.hold(LONG_MS);
        Thread.currentThread().interrupt();
        try {
            assertEquals(PageTransitionEventGate.Release.INTERRUPTED, gate.awaitRelease(interrupted, deliver));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void interruptedTaskOfADispatchedLoadWhosePageNeverStartsReportsTheDeadline() throws Exception {
        clock.freeze();
        final long reload = gate.hold(SHORT_MS);
        assertTrue(dispatch(reload));
        final Object[] result = new Object[2];
        final Thread task = daemon(() -> {
            Thread.currentThread().interrupt();
            result[0] = gate.awaitRelease(reload, deliver);
            result[1] = Thread.currentThread().isInterrupted();
        });
        task.start();
        // A pending interrupt makes the first wait throw at once, so this is its wait after taking it,
        // on its live navigation: the clock has not moved, so that load has not expired.
        awaitThreadState(task, Thread.State.TIMED_WAITING);
        assertTrue(gate.isLoadOnItsWay());
        // Its page never starts: the deadline, not the interrupt, ends that wait.
        clock.advance(TimeUnit.MILLISECONDS.toNanos(SHORT_MS));
        joinOrFail(task);
        assertEquals(PageTransitionEventGate.Release.DEADLINE, result[0]);
        assertEquals("the interrupt is kept", Boolean.TRUE, result[1]);
        assertFalse(gate.isHolding());
    }

    @Test
    public void dispatchFailedOnlyEndsADispatchingLoad() {
        final long reload = gate.hold(SHORT_MS);
        gate.dispatchFailed(reload, deliver);
        assertTrue("a pending load is left to its dispatch or cancel", gate.isHolding());
        assertFalse(gate.awaitPluginThreadRelease(reload, deliver));
    }

    @Test
    public void deadlineRestartsWhenTheNavigationStarts() throws Exception {
        final long timeoutMs = 1_000;
        // The clock only moves when the test moves it, so no pause of a thread can expire a deadline.
        clock.freeze();
        final long reload = gate.hold(timeoutMs);
        assertTrue(gate.markDispatched(reload));
        // The dispatch stalls before loadUrl past the deadline set by hold.
        clock.advance(TimeUnit.MILLISECONDS.toNanos(timeoutMs + 200));
        gate.navigationStarted(reload);
        // A deadline that did not restart would end the wait at once.
        final ParkedTask task = ParkedTask.start(gate, reload, deliver);
        assertTrue(gate.pageStarted());
        assertTrue("released by the page start, not the deadline", task.result());
    }

    @Test
    public void reloadThatGivesUpBeforeDispatchingEndsTheHold() {
        final long reload = gate.hold(LONG_MS);
        assertTrue(gate.offerOrDeliver("set", deliver));
        gate.releaseUndispatched(reload, deliver);
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
        assertTrue("its late task does not park", gate.awaitPluginThreadRelease(reload, deliver));
    }

    @Test
    public void lateTaskOfAnEndedHoldDoesNotParkOnALaterHold() {
        final long first = gate.hold(LONG_MS);
        gate.releaseUndispatched(first, deliver);
        final long second = gate.hold(LONG_MS);
        assertTrue(gate.awaitPluginThreadRelease(first, deliver));
        assertTrue(gate.isHolding());
        assertFalse("its dispatch loads unheld", dispatch(first));
        pageStartsAndItsCleanupRuns();
        assertTrue("the later hold is unaffected", gate.isHolding());
        assertTrue(dispatch(second));
    }

    @Test
    public void undispatchedReleaseOfADispatchedLoadChangesNothing() {
        final long reload = gate.hold(LONG_MS);
        assertTrue(dispatch(reload));
        gate.releaseUndispatched(reload, deliver);
        assertTrue("its page is still on its way", gate.isHolding());
    }

    @Test
    public void overlappingReloadKeepsTheHoldUntilItsOwnPageStarts() {
        final long first = gate.hold(LONG_MS);
        assertTrue(dispatch(first));
        final long second = gate.hold(SHORT_MS);
        assertTrue(gate.offerOrDeliver("set", deliver));
        assertTrue(gate.pageStarted());
        gate.cleanupDone(deliver);
        assertTrue("the second reload has not dispatched", gate.isHolding());
        assertTrue("the first task stops parking once its page started", gate.awaitPluginThreadRelease(first, deliver));
        assertFalse("the second task keeps parking", gate.awaitPluginThreadRelease(second, deliver));
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void lateDispatchOfAnOverlappedReloadIsStillHeld() {
        final long first = gate.hold(LONG_MS);
        final long second = gate.hold(LONG_MS);
        assertTrue(dispatch(second));
        assertTrue(gate.pageStarted());
        gate.cleanupDone(deliver);
        assertTrue("the first reload has not dispatched", gate.isHolding());
        assertTrue(dispatch(first));
        pageStartsAndItsCleanupRuns();
        assertFalse(gate.isHolding());
    }

    @Test
    public void onlyOneLoadIsOnItsWayAtATime() {
        final long first = gate.hold(LONG_MS);
        assertTrue(dispatch(first));
        final long second = gate.hold(LONG_MS);
        assertFalse("a second load waits while the first is on its way", dispatch(second));
        assertTrue(gate.offerOrDeliver("set", deliver));
        assertTrue(gate.pageStarted());
        gate.cleanupDone(deliver);
        assertTrue("the page start stands for the first load only", gate.isHolding());
        assertTrue("the refused load is still pending and can dispatch now", dispatch(second));
        pageStartsAndItsCleanupRuns();
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void cancelledOverlappedReloadStopsParkingSoTheNewerReloadCanDispatch() throws Exception {
        final long first = gate.hold(LONG_MS);
        final ParkedTask firstTask = ParkedTask.start(gate, first, deliver);
        final long second = gate.hold(SHORT_MS);
        gate.releaseUndispatched(first, deliver);
        assertTrue("released by the cancel, not the deadline", firstTask.result());
        assertTrue(gate.isHolding());
        assertFalse("the newer reload's task still parks", gate.awaitPluginThreadRelease(second, deliver));
    }

    @Test
    public void cancelledReloadKeepsParkingUntilTheLoadOnItsWayEnds() throws Exception {
        // The clock only moves when the test moves it.
        clock.freeze();
        final long dispatched = gate.hold(SHORT_MS);
        assertTrue(dispatch(dispatched));
        final long cancelled = gate.hold(LONG_MS);
        gate.releaseUndispatched(cancelled, deliver);
        assertTrue(gate.isHolding());
        final boolean[] result = new boolean[1];
        final Thread task = daemon(() -> result[0] = gate.awaitPluginThreadRelease(cancelled, deliver));
        task.start();
        // The dispatched page never starts: the task keeps protecting it until its deadline. Before
        // it, the task checks again and goes back to waiting, with the navigation still on its way.
        awaitThreadState(task, Thread.State.TIMED_WAITING);
        wakeWithoutChangeAndAwaitRecheck(task, Thread.State.TIMED_WAITING);
        assertTrue("the navigation is still on its way before its deadline", gate.isLoadOnItsWay());
        assertTrue(gate.isHolding());
        // At the deadline the task retires the load itself, without a page start.
        clock.advance(TimeUnit.MILLISECONDS.toNanos(SHORT_MS));
        wakeWithoutChange();
        joinOrFail(task);
        assertTrue(result[0]);
        assertFalse(gate.isLoadOnItsWay());
        assertFalse(gate.isHolding());
    }

    @Test
    public void cancelWhilePageStartCleanupIsQueuedLetsTheCleanupEndTheHold() {
        final long first = gate.hold(LONG_MS);
        assertTrue(dispatch(first));
        assertTrue(gate.offerOrDeliver("set", deliver));
        assertTrue(gate.pageStarted());
        final long second = gate.hold(LONG_MS);
        gate.releaseUndispatched(second, deliver);
        assertTrue("events wait for the queued cleanup", gate.isHolding());
        assertTrue(delivered.isEmpty());
        gate.cleanupDone(deliver);
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void cleanupDoesNotEndAHoldJoinedAfterThePageStart() {
        final long first = gate.hold(LONG_MS);
        assertTrue(dispatch(first));
        assertTrue(gate.pageStarted());
        final long second = gate.hold(LONG_MS);
        gate.cleanupDone(deliver);
        assertTrue(gate.isHolding());
        assertTrue(dispatch(second));
        pageStartsAndItsCleanupRuns();
        assertFalse(gate.isHolding());
    }

    @Test
    public void interruptedTaskStopsParkingAndKeepsItsInterrupt() {
        final long reload = gate.hold(LONG_MS);
        assertTrue(gate.offerOrDeliver("set", deliver));
        Thread.currentThread().interrupt();
        try {
            assertFalse(gate.awaitPluginThreadRelease(reload, deliver));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertFalse(gate.isHolding());
        assertEquals(Collections.singletonList("set"), delivered);
    }

    @Test
    public void holdWaitsForAnImmediateDeliveryInProgress() throws Exception {
        final List<String> order = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch delivering = new CountDownLatch(1);
        final CountDownLatch finishDelivery = new CountDownLatch(1);
        final Thread producer = daemon(() ->
            gate.offerOrDeliver("appReady", (event) -> {
                delivering.countDown();
                awaitQuietly(finishDelivery);
                order.add("delivered " + event);
            })
        );
        final Thread reload = daemon(() -> {
            gate.hold(LONG_MS);
            order.add("hold");
        });
        try {
            producer.start();
            assertTrue(delivering.await(5, TimeUnit.SECONDS));
            reload.start();
            awaitThreadState(reload, Thread.State.BLOCKED);
        } finally {
            finishDelivery.countDown();
        }
        joinOrFail(reload);
        joinOrFail(producer);
        assertEquals(Arrays.asList("delivered appReady", "hold"), order);
    }

    @Test
    public void eventOfferedDuringTheFinalDeliveryGoesOutAfterTheHeldOnes() throws Exception {
        final long reload = gate.hold(LONG_MS);
        assertTrue(gate.offerOrDeliver("set", deliver));
        assertTrue(dispatch(reload));
        assertTrue(gate.pageStarted());
        final Thread[] producer = new Thread[1];
        gate.cleanupDone((event) -> {
            if (producer[0] == null) {
                producer[0] = daemon(() -> gate.offerOrDeliver("download", deliver));
                producer[0].start();
                awaitThreadState(producer[0], Thread.State.BLOCKED);
            }
            delivered.add(event);
        });
        joinOrFail(producer[0]);
        assertEquals(Arrays.asList("set", "download"), delivered);
    }

    /**
     * Admits the load and starts its navigation, as a dispatch that reached loadUrl does (held or
     * not). Returns true when it loaded under the hold.
     */
    private boolean dispatch(final long id) {
        final PageTransitionEventGate.Admission admission = gate.admitDispatch(id, deliver);
        if (admission == PageTransitionEventGate.Admission.WAIT) {
            return false;
        }
        gate.navigationStarted(id);
        return admission == PageTransitionEventGate.Admission.HELD;
    }

    private void pageStartsAndItsCleanupRuns() {
        assertTrue(gate.pageStarted());
        gate.cleanupDone(deliver);
    }

    /** Nanosecond clock that follows System.nanoTime, except while frozen. */
    private static final class PausableClock implements LongSupplier {

        private boolean frozen = false;
        private long base = 0L;
        private long realAt = System.nanoTime();

        @Override
        public synchronized long getAsLong() {
            return frozen ? base : base + (System.nanoTime() - realAt);
        }

        synchronized void freeze() {
            base = getAsLong();
            frozen = true;
        }

        synchronized void resume() {
            realAt = System.nanoTime();
            frozen = false;
        }

        /** Moves a frozen clock forward. */
        synchronized void advance(final long nanos) {
            assertTrue("only a frozen clock is moved by hand", frozen);
            base += nanos;
        }
    }

    /** A plugin thread task parked in the gate. */
    private static final class ParkedTask {

        private final Thread thread;
        private final boolean[] result = new boolean[1];

        private ParkedTask(final PageTransitionEventGate<String> gate, final long id, final Consumer<String> deliver) {
            this.thread = daemon(() -> result[0] = gate.awaitPluginThreadRelease(id, deliver));
        }

        static ParkedTask start(final PageTransitionEventGate<String> gate, final long id, final Consumer<String> deliver) {
            final ParkedTask task = new ParkedTask(gate, id, deliver);
            task.thread.start();
            // The gate has a single wait, so a fresh thread in TIMED_WAITING is parked there.
            awaitThreadState(task.thread, Thread.State.TIMED_WAITING);
            return task;
        }

        boolean result() throws InterruptedException {
            joinOrFail(thread);
            return result[0];
        }
    }

    private static Thread daemon(final Runnable body) {
        final Thread thread = new Thread(body);
        thread.setDaemon(true);
        return thread;
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinOrFail(final Thread thread) throws InterruptedException {
        thread.join(5_000);
        assertFalse("thread did not finish", thread.isAlive());
    }

    /**
     * Wakes a task parked in the gate without changing any load, and waits until it has run its checks
     * again and is back in a wait: notified, it is BLOCKED on the lock this method holds, and WAITING
     * again only once it re-ran its loop.
     */
    private void wakeWithoutChangeAndAwaitRecheck(final Thread task) throws Exception {
        wakeWithoutChangeAndAwaitRecheck(task, Thread.State.WAITING);
    }

    /** Wakes the tasks parked in the gate without changing any load. */
    private void wakeWithoutChange() throws Exception {
        final java.lang.reflect.Field field = PageTransitionEventGate.class.getDeclaredField("lock");
        field.setAccessible(true);
        final Object lock = field.get(gate);
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    /**
     * As {@link #wakeWithoutChangeAndAwaitRecheck(Thread)}, for a task that goes back to
     * {@code waitState} (WAITING or TIMED_WAITING).
     */
    private void wakeWithoutChangeAndAwaitRecheck(final Thread task, final Thread.State waitState) throws Exception {
        final java.lang.reflect.Field field = PageTransitionEventGate.class.getDeclaredField("lock");
        field.setAccessible(true);
        final Object lock = field.get(gate);
        synchronized (lock) {
            lock.notifyAll();
            awaitThreadState(task, Thread.State.BLOCKED);
        }
        awaitThreadState(task, waitState);
    }

    /** Waits up to 5 s for {@code thread} to reach {@code state}, failing the test otherwise. */
    private static void awaitThreadState(final Thread thread, final Thread.State state) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != state) {
            assertTrue("thread did not reach " + state + ", it is " + thread.getState(), System.nanoTime() < deadline);
            Thread.onSpinWait();
        }
    }

    @Test
    public void eventOfferedAfterADeadlineTheBarrierDidNotEndEndsTheExpiredLoad() {
        final java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final List<String> delivered = new ArrayList<>();
        final java.util.function.Consumer<String> deliver = delivered::add;
        final long id = clocked.hold(SHORT_MS);
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(id, deliver));
        clocked.navigationStarted(id);
        assertTrue(clocked.offerOrDeliver("held", deliver));
        // Before its deadline the event is still held.
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(SHORT_MS) - 1);
        assertTrue(clocked.offerOrDeliver("still held", deliver));
        assertTrue(delivered.isEmpty());
        // Its page never starts, and the plugin thread task that would end it at the deadline has not
        // run: the next event ends the expired load and goes out after the held ones.
        now.addAndGet(1);
        // As the plugin calls it: the immediate callback sends only the offered event, the drain sends
        // the held ones.
        final java.util.function.Consumer<String> immediate = (event) -> delivered.add("now:after");
        assertFalse(clocked.offerOrDeliver("after", immediate, deliver));
        assertEquals(java.util.Arrays.asList("held", "still held", "now:after"), delivered);
        assertFalse(clocked.isHolding());
        assertFalse(clocked.isLoadOnItsWay());
    }

    @Test
    public void replayedEventOfferedAfterADeadlineStillGoesOutBeforeTheHeldOnes() {
        final java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final List<String> delivered = new ArrayList<>();
        final java.util.function.Consumer<String> deliver = delivered::add;
        final long id = clocked.hold(SHORT_MS);
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(id, deliver));
        clocked.navigationStarted(id);
        assertTrue(clocked.offerOrDeliver("held", deliver));
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(SHORT_MS));
        // A retained event Capacitor replays after the deadline ends the expired load, and still goes
        // out before the events emitted during the hold, once, through the drain.
        final java.util.function.Consumer<String> immediate = (event) -> delivered.add("now:" + event);
        assertFalse(clocked.offerReplayOrDeliver("replayed", immediate, deliver));
        assertEquals(java.util.Arrays.asList("replayed", "held"), delivered);
        assertFalse(clocked.isHolding());
    }

    @Test
    public void replayedEventAfterAnUnheldLoadExpiredWithNoHoldGoesOutAtOnce() {
        final java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000L);
        final PageTransitionEventGate<String> clocked = new PageTransitionEventGate<>(now::get);
        final List<String> delivered = new ArrayList<>();
        final java.util.function.Consumer<String> deliver = delivered::add;
        // The reload's own load ended before it dispatched, so the hold is gone and it loads UNHELD.
        final long id = clocked.hold(SHORT_MS);
        clocked.releaseUndispatched(id, deliver);
        assertFalse(clocked.isHolding());
        assertEquals(PageTransitionEventGate.Admission.UNHELD, clocked.admitDispatch(id, deliver));
        clocked.navigationStarted(id);
        // Its page never starts. Past its deadline, a retained event Capacitor replays (and already took
        // out of its retained queue) ends the expired load and goes out at once: no hold is left to drain it.
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(SHORT_MS));
        final java.util.function.Consumer<String> immediate = (event) -> delivered.add("now:" + event);
        assertFalse(clocked.offerReplayOrDeliver("replayed", immediate, deliver));
        assertEquals(java.util.Arrays.asList("now:replayed"), delivered);
        assertFalse(clocked.isHolding());
        assertFalse(clocked.isLoadOnItsWay());
        // Nothing stayed queued for a later hold.
        final long next = clocked.hold(SHORT_MS);
        assertEquals(PageTransitionEventGate.Admission.HELD, clocked.admitDispatch(next, deliver));
        clocked.dispatchFailed(next, deliver);
        assertEquals(java.util.Arrays.asList("now:replayed"), delivered);
    }
}
