package ee.forgr.capacitor_updater;

import ee.forgr.capacitor_updater.Compat.Consumer;
import ee.forgr.capacitor_updater.Compat.LongSupplier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Holds plugin traffic while the WebView replaces the current document.
 *
 * Capacitor answers plugin calls and listener events from background threads through the reply
 * proxy of the page that last messaged it. Older WebView builds (83 on the API 30 image) check
 * that proxy once on the calling thread, then post the native send to the UI thread without a
 * second check. A message sent just before the outgoing frame is destroyed then crashes natively.
 * The plugin holds its events and parks Capacitor's plugin thread from the reload dispatch until
 * the next page starts, so neither its events nor replies sent from the plugin thread reach the
 * outgoing page in that window.
 *
 * Out of scope: a reply to a plugin call that the plugin resolves from its own worker thread, as
 * download does. The page that made the call is waiting for that reply, and holding it would need
 * every such call to go through this gate.
 *
 * Every reload gets an id and its load moves PENDING (not dispatched yet), then DISPATCHING (its
 * dispatch runs: marked, navigation not started), then DISPATCHED (its page is on its way), then
 * DONE. A load is on its way while DISPATCHING or DISPATCHED. The rules:
 *
 * 1. At most one load is on its way: {@link #admitDispatch} answers WAIT while another load is,
 *    and the plugin posts its dispatch again until {@link #isLoadOnItsWay} is false. A page start then makes
 *    that load DONE. onPageStarted carries no navigation id, so this keeps a page start from standing
 *    for more than one load. The time a reload waits behind that load does not count against its
 *    dispatch budget (see awaitReloadDispatch in the plugin). When a load on its way ends, every
 *    PENDING load gets at least one full timeout from then, so a queued reload's deadline does not
 *    run while it waits. Both are capped at {@link #PENDING_MAX_TIMEOUTS} timeouts in all.
 * 2. Only the dispatch ends a DISPATCHING load: {@link #navigationStarted} after loadUrl, or
 *    {@link #dispatchFailed} when navigation did not start. No deadline applies to any load
 *    meanwhile. A DISPATCHED load is DONE at a page start, or once its deadline passes: the fallback
 *    for a page that never starts. That deadline restarts at {@link #navigationStarted}. A PENDING
 *    load is DONE when its reload gives up ({@link #releaseUndispatched}) or at its own deadline.
 *    The hold never fails a reload: a dispatch whose load is already DONE, or past its deadline,
 *    loads without the hold (UNHELD), after its events were released. An UNHELD load holds no
 *    events but still takes the one place on its way, through the same calls: a page start then
 *    ends it, never the load of a later reload. Its deadline is the timeout of the latest hold.
 *    A DISPATCHED load (held or not) whose deadline passed no longer counts as on its way, and
 *    the next {@link #admitDispatch} ends it, even when no task parks for it yet (a plugin thread
 *    still busy before its barrier).
 * 3. A reload's plugin thread task parks while its own load is PENDING or any load is on its way,
 *    even once its own load or hold is gone (a late barrier).
 *    It waits on the load on its way: with no deadline while that load is DISPATCHING, then until
 *    its page starts or its deadline passes. With no load on its way, it waits until its own PENDING
 *    load's deadline at most. An interrupt only cuts short that last wait.
 * 4. The hold ends once every load is DONE and no page start cleanup is queued. Events then go out
 *    in order: first the ones Capacitor already retained and replayed during the hold, then the
 *    ones emitted during the hold.
 */
final class PageTransitionEventGate<T> {

    /** Never returned by {@link #hold}. */
    static final long NO_HOLD = 0L;

    private enum State {
        PENDING,
        DISPATCHING,
        DISPATCHED,
        DONE
    }

    /** Why a plugin thread task stopped waiting in {@link #awaitRelease}. */
    enum Release {
        /** No load of its own is pending and no load is on its way. */
        RELEASED,
        /** A deadline ended its own load before its page started. */
        DEADLINE,
        /** An interrupt cut short the wait of its own PENDING load, with no load on its way. */
        INTERRUPTED
    }

    /** When a load on its way ends, each PENDING load gets a full timeout again, up to this many timeouts in all. */
    static final int PENDING_MAX_TIMEOUTS = 3;

    private static final class Load {

        final long id;
        State state = State.PENDING;
        final long timeoutNanos;
        long deadlineNanos;
        // Latest deadline a PENDING load can reach while its deadline is paused.
        final long pendingCapNanos;

        Load(final long id, final long timeoutNanos, final long now) {
            this.id = id;
            this.timeoutNanos = timeoutNanos;
            this.deadlineNanos = now + timeoutNanos;
            this.pendingCapNanos = now + PENDING_MAX_TIMEOUTS * timeoutNanos;
        }
    }

    private final Object lock = new Object();
    // Loads of the current hold. The hold is active while this is not empty.
    private final Map<Long, Load> loads = new HashMap<>();
    private final List<T> replayed = new ArrayList<>();
    private final List<T> held = new ArrayList<>();
    private long lastId = NO_HOLD;
    private int queuedCleanups = 0;
    // The load of a dispatch admitted UNHELD while it is on its way. It holds no events.
    private Load unheld = null;
    private long lastTimeoutNanos = 0L;
    private long lastLoadEndedNanos;
    private final LongSupplier clock;

    PageTransitionEventGate() {
        this(System::nanoTime);
    }

    /** {@code clock} reads nanoseconds, as System.nanoTime does: tests control it. */
    PageTransitionEventGate(final LongSupplier clock) {
        this.clock = clock;
        this.lastLoadEndedNanos = clock.getAsLong();
    }

    /**
     * Starts a hold, or joins the active one, and returns this reload's id. {@code timeoutMs} is how
     * long its load may stay PENDING (renewed while it waits behind another load, capped at
     * {@link #PENDING_MAX_TIMEOUTS} timeouts), and how long its page may take to start once loadUrl
     * returned. It does not bound the whole wait of its plugin thread task: the time its dispatch
     * runs (DISPATCHING) has no deadline.
     */
    long hold(final long timeoutMs) {
        synchronized (lock) {
            final long id = ++lastId;
            lastTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
            loads.put(id, new Load(id, lastTimeoutNanos, clock.getAsLong()));
            return id;
        }
    }

    boolean isHolding() {
        synchronized (lock) {
            return !loads.isEmpty();
        }
    }

    /**
     * Holds the event, or delivers it at once when no hold is active. Delivery runs under the lock,
     * so a reload cannot start its hold, and then its load, while an event that found no hold is
     * still being handed to the outgoing page. Returns true when the event was held.
     */
    boolean offerOrDeliver(final T event, final Consumer<T> deliver) {
        return offer(held, event, deliver, deliver);
    }

    /**
     * {@link #offerOrDeliver}, where {@code deliver} sends only {@code event} and {@code drain} sends
     * the held events that go out first if this call ends an expired load.
     */
    boolean offerOrDeliver(final T event, final Consumer<T> deliver, final Consumer<T> drain) {
        return offer(held, event, deliver, drain);
    }

    /** Like {@link #offerOrDeliver}, for an event Capacitor had retained: it goes out before events emitted during the hold. */
    boolean offerReplayOrDeliver(final T event, final Consumer<T> deliver) {
        return offer(replayed, event, deliver, deliver);
    }

    /** {@link #offerReplayOrDeliver} with a separate {@code drain}, as in {@link #offerOrDeliver(Object, Consumer, Consumer)}. */
    boolean offerReplayOrDeliver(final T event, final Consumer<T> deliver, final Consumer<T> drain) {
        return offer(replayed, event, deliver, drain);
    }

    private boolean offer(final List<T> queue, final T event, final Consumer<T> deliver, final Consumer<T> drain) {
        synchronized (lock) {
            // A load whose page did not start by its deadline ends now, even if the plugin thread task
            // that would end it has not run yet: the events it held go out before this one.
            final Load onItsWay = loadOnItsWayLocked();
            if (onItsWay != null && expiredLocked(onItsWay)) {
                endLoadOnItsWayLocked(onItsWay);
                if (queue == replayed && !loads.isEmpty()) {
                    // A retained event goes out before the events emitted during the hold: queue it
                    // first, so the drain sends it ahead of them (or it stays held with them). With no
                    // hold (an expired UNHELD load), it falls through and is delivered at once.
                    queue.add(event);
                    settleLocked(drain);
                    return !loads.isEmpty();
                }
                settleLocked(drain);
            }
            if (!loads.isEmpty()) {
                queue.add(event);
                return true;
            }
            deliver.accept(event);
            return false;
        }
    }

    /** What a reload's dispatch may do, from {@link #admitDispatch}. */
    enum Admission {
        /** Load now under the hold, then call {@link #navigationStarted} or {@link #dispatchFailed}. */
        HELD,
        /**
         * Load now without the hold: its own load already ended (deadline or interrupt), so it holds
         * no events. This ends only its own part of the hold: held events go out once no other load
         * and no queued page-start cleanup keeps the hold active, which may be later. It still takes
         * the place on its way: call {@link #navigationStarted} or {@link #dispatchFailed} as for HELD.
         */
        UNHELD,
        /** Another load is on its way: do not load yet, try again once it ends. */
        WAIT
    }

    /**
     * Call right before reload {@code id} dispatches its load. The hold never makes a reload fail:
     * a load whose deadline passed (or that ended early) is DONE, its events are released, and it
     * loads without the hold. Only another load on its way makes the dispatch wait (rule 1).
     */
    Admission admitDispatch(final long id, final Consumer<T> deliver) {
        synchronized (lock) {
            final Load stale = loadOnItsWayLocked();
            if (stale != null && expiredLocked(stale)) {
                // Its page never started: the fallback a parked task would apply at its deadline.
                endLoadOnItsWayLocked(stale);
                settleLocked(deliver);
            }
            if (anyOnItsWayLocked()) {
                return Admission.WAIT;
            }
            final Load load = loads.get(id);
            if (load != null && load.state == State.PENDING && load.deadlineNanos - clock.getAsLong() > 0) {
                load.state = State.DISPATCHING;
                return Admission.HELD;
            }
            if (load != null && load.state == State.PENDING) {
                // Past its (refreshed) deadline: never left PENDING, never loaded under a stale hold.
                load.state = State.DONE;
                settleLocked(deliver);
            }
            unheld = new Load(id, load != null ? load.timeoutNanos : lastTimeoutNanos, clock.getAsLong());
            unheld.state = State.DISPATCHING;
            return Admission.UNHELD;
        }
    }

    /** {@link #admitDispatch} for tests: true when it admitted the load under the hold. */
    boolean markDispatched(final long id) {
        return admitDispatch(id, (event) -> {}) == Admission.HELD;
    }

    /**
     * Right before the plugin barrier posts navigation for reload {@code id}, extend its PENDING
     * deadline by at least one hold timeout from now, up to {@link #PENDING_MAX_TIMEOUTS} timeouts in
     * all. Returns false when the cap has passed so the dispatch must not load.
     */
    boolean refreshPendingDeadlineBeforeBarrierDispatch(final long id, final Consumer<T> deliver) {
        synchronized (lock) {
            final Load load = loads.get(id);
            if (load == null) {
                return false;
            }
            if (load.state != State.PENDING) {
                return load.state != State.DONE;
            }
            final long now = clock.getAsLong();
            final long remainingCap = load.pendingCapNanos - now;
            if (remainingCap <= 0) {
                load.state = State.DONE;
                settleLocked(deliver);
                return false;
            }
            final long remaining = Math.min(Math.max(load.deadlineNanos - now, load.timeoutNanos), remainingCap);
            load.deadlineNanos = now + remaining;
            lock.notifyAll();
            return true;
        }
    }

    /** Called right after reload {@code id} started its navigation (loadUrl returned). */
    void navigationStarted(final long id) {
        synchronized (lock) {
            final Load load = dispatchingLocked(id);
            if (load != null) {
                load.state = State.DISPATCHED;
                load.deadlineNanos = clock.getAsLong() + load.timeoutNanos;
                lock.notifyAll();
            }
        }
    }

    /** Called when reload {@code id} marked its load dispatched but its navigation did not start. */
    void dispatchFailed(final long id, final Consumer<T> deliver) {
        synchronized (lock) {
            final Load load = dispatchingLocked(id);
            if (load != null) {
                endLoadOnItsWayLocked(load);
                settleLocked(deliver);
            }
        }
    }

    /** When the last load on its way ended (page start, failed dispatch or deadline), on this gate's clock. */
    long lastLoadEndedNanos() {
        synchronized (lock) {
            return lastLoadEndedNanos;
        }
    }

    /** Whether a load is dispatching, or dispatched with its page not started yet. */
    boolean isLoadOnItsWay() {
        synchronized (lock) {
            final Load onItsWay = loadOnItsWayLocked();
            return onItsWay != null && !expiredLocked(onItsWay);
        }
    }

    /** Called when reload {@code id} gives up before dispatching its load. */
    void releaseUndispatched(final long id, final Consumer<T> deliver) {
        synchronized (lock) {
            final Load load = loads.get(id);
            if (load != null && load.state == State.PENDING) {
                load.state = State.DONE;
                settleLocked(deliver);
            }
        }
    }

    /**
     * Called when a page starts. Returns true when a hold is active: the caller must then run its
     * page start cleanup and call {@link #cleanupDone} after it, which can end the hold.
     */
    boolean pageStarted() {
        synchronized (lock) {
            final Load onItsWay = loadOnItsWayLocked();
            if (onItsWay != null && onItsWay.state == State.DISPATCHED) {
                endLoadOnItsWayLocked(onItsWay);
                lock.notifyAll();
            }
            if (loads.isEmpty()) {
                return false;
            }
            queuedCleanups++;
            lock.notifyAll();
            return true;
        }
    }

    /** Called once the cleanup of a page start that {@link #pageStarted} reported has run. */
    void cleanupDone(final Consumer<T> deliver) {
        synchronized (lock) {
            if (queuedCleanups > 0) {
                queuedCleanups--;
                settleLocked(deliver);
            }
        }
    }

    /**
     * Parks the plugin thread task of reload {@code id} while its load is PENDING or any load is on
     * its way. While a load is on its way, the task waits on that load: for as long as it is
     * DISPATCHING, then until its page starts or its own deadline passes (it is then DONE). Once no
     * load is on its way, a PENDING load of its own ends at its deadline. An interrupt only cuts
     * short that last wait, never the wait on a load on its way. Returns why it stopped waiting.
     * The interrupt, if any was taken, is set again on return, whatever the outcome.
     */
    Release awaitRelease(final long id, final Consumer<T> deliver) {
        boolean interrupted = false;
        Release ended = Release.RELEASED;
        try {
            synchronized (lock) {
                while (true) {
                    final Load own = loads.get(id);
                    // A late task whose own load already ended, or whose hold is gone, still parks
                    // while another load is on its way, but never for a load that is only PENDING.
                    if ((own == null || own.state != State.PENDING) && !anyOnItsWayLocked()) {
                        return ended;
                    }
                    final Load onItsWay = loadOnItsWayLocked();
                    try {
                        if (onItsWay != null && onItsWay.state == State.DISPATCHING) {
                            // Only its dispatch ends it, and both its exits notify: wait untimed.
                            lock.wait();
                            continue;
                        }
                        final Load waitedOn = onItsWay != null ? onItsWay : own;
                        final long remainingNanos = waitedOn.deadlineNanos - clock.getAsLong();
                        if (remainingNanos <= 0 || (interrupted && onItsWay == null)) {
                            if (waitedOn == onItsWay) {
                                endLoadOnItsWayLocked(waitedOn);
                            } else {
                                waitedOn.state = State.DONE;
                            }
                            // Its own load, held or unheld (a late barrier's), not another reload's.
                            if (waitedOn.id == id) {
                                ended = remainingNanos <= 0 ? Release.DEADLINE : Release.INTERRUPTED;
                            }
                            settleLocked(deliver);
                            continue;
                        }
                        // Always positive here, so the wait releases the lock.
                        TimeUnit.NANOSECONDS.timedWait(lock, remainingNanos);
                    } catch (final InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** {@link #awaitRelease}, true when it returned {@link Release#RELEASED}. */
    boolean awaitPluginThreadRelease(final long id, final Consumer<T> deliver) {
        return awaitRelease(id, deliver) == Release.RELEASED;
    }

    // Ends the load on its way. Every PENDING load queued behind it gets at least one full timeout
    // from now: a queued reload's deadline does not run while it waits (capped in all).
    private void endLoadOnItsWayLocked(final Load onItsWay) {
        onItsWay.state = State.DONE;
        if (onItsWay == unheld) {
            unheld = null;
        }
        final long now = clock.getAsLong();
        lastLoadEndedNanos = now;
        for (final Load load : loads.values()) {
            if (load.state == State.PENDING) {
                // Offsets from now, so the comparisons hold across a nanoTime wrap.
                final long remaining = Math.min(Math.max(load.deadlineNanos - now, load.timeoutNanos), load.pendingCapNanos - now);
                load.deadlineNanos = now + remaining;
            }
        }
    }

    // The DISPATCHING load of reload id, held or not.
    private Load dispatchingLocked(final long id) {
        if (unheld != null && unheld.id == id && unheld.state == State.DISPATCHING) {
            return unheld;
        }
        final Load load = loads.get(id);
        return load != null && load.state == State.DISPATCHING ? load : null;
    }

    // A DISPATCHED load whose page did not start by its deadline. A DISPATCHING one never expires.
    private boolean expiredLocked(final Load load) {
        return load.state == State.DISPATCHED && load.deadlineNanos - clock.getAsLong() <= 0;
    }

    // At most one load is on its way (rule 1).
    private Load loadOnItsWayLocked() {
        if (unheld != null) {
            return unheld;
        }
        for (final Load load : loads.values()) {
            if (load.state == State.DISPATCHING || load.state == State.DISPATCHED) {
                return load;
            }
        }
        return null;
    }

    private boolean anyOnItsWayLocked() {
        return loadOnItsWayLocked() != null;
    }

    // Wakes parked tasks so they re-check, and ends the hold once every load is DONE and no cleanup
    // is queued. Delivery runs under the lock so an event offered concurrently goes out after these.
    private void settleLocked(final Consumer<T> deliver) {
        lock.notifyAll();
        if (loads.isEmpty() || queuedCleanups > 0) {
            return;
        }
        for (final Load load : loads.values()) {
            if (load.state != State.DONE) {
                return;
            }
        }
        loads.clear();
        final List<T> pending = new ArrayList<>(replayed);
        pending.addAll(held);
        replayed.clear();
        held.clear();
        for (final T event : pending) {
            deliver.accept(event);
        }
    }
}
