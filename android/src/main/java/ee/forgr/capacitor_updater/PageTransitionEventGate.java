package ee.forgr.capacitor_updater;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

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
 * Every reload gets an id and its load moves PENDING (not dispatched yet), then DISPATCHED (its
 * page is on its way), then DONE. The rules:
 *
 * 1. At most one load is DISPATCHED: {@link #markDispatched} refuses while another load is, and
 *    the plugin posts its dispatch again until {@link #isLoadOnItsWay} is false. A page start then
 *    makes that load DONE. onPageStarted carries no navigation id, so this keeps a page start from
 *    standing for more than one load.
 * 2. A load that gives up before dispatching, whose dispatch fails before its navigation starts, or
 *    whose plugin thread task reaches its deadline, is DONE. The deadline is {@code timeoutMs} from
 *    {@link #hold}, and restarts at {@link #markDispatched} under the same lock, so a dispatched load
 *    only times out when its page has not started {@code timeoutMs} after its dispatch began: the
 *    same fallback as a page that never starts.
 * 3. A reload's plugin thread task parks while its own load is PENDING or any load is DISPATCHED,
 *    until its deadline at most.
 * 4. The hold ends once every load is DONE and no page start cleanup is queued. Events then go out
 *    in order: first the ones Capacitor already retained and replayed during the hold, then the
 *    ones emitted during the hold.
 */
final class PageTransitionEventGate<T> {

    /** Never returned by {@link #hold}. */
    static final long NO_HOLD = 0L;

    private enum State {
        PENDING,
        DISPATCHED,
        DONE
    }

    private static final class Load {

        State state = State.PENDING;
        final long timeoutNanos;
        long deadlineNanos;

        Load(final long timeoutNanos) {
            this.timeoutNanos = timeoutNanos;
            this.deadlineNanos = System.nanoTime() + timeoutNanos;
        }
    }

    private final Object lock = new Object();
    // Loads of the current hold. The hold is active while this is not empty.
    private final Map<Long, Load> loads = new HashMap<>();
    private final List<T> replayed = new ArrayList<>();
    private final List<T> held = new ArrayList<>();
    private long lastId = NO_HOLD;
    private int queuedCleanups = 0;

    /** Starts a hold, or joins the active one, and returns this reload's id. Its plugin thread task parks for {@code timeoutMs} at most. */
    long hold(final long timeoutMs) {
        synchronized (lock) {
            final long id = ++lastId;
            loads.put(id, new Load(TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs))));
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
        return offer(held, event, deliver);
    }

    /** Like {@link #offerOrDeliver}, for an event Capacitor had retained: it goes out before events emitted during the hold. */
    boolean offerReplayOrDeliver(final T event, final Consumer<T> deliver) {
        return offer(replayed, event, deliver);
    }

    private boolean offer(final List<T> queue, final T event, final Consumer<T> deliver) {
        synchronized (lock) {
            if (!loads.isEmpty()) {
                queue.add(event);
                return true;
            }
            deliver.accept(event);
            return false;
        }
    }

    /**
     * Call right before reload {@code id} dispatches its load. Returns false when its load is no
     * longer PENDING (it timed out, or its hold ended), or while another load is on its way: the
     * caller must not load then.
     */
    boolean markDispatched(final long id) {
        synchronized (lock) {
            final Load load = loads.get(id);
            if (load == null || load.state != State.PENDING || anyDispatchedLocked()) {
                return false;
            }
            load.state = State.DISPATCHED;
            load.deadlineNanos = System.nanoTime() + load.timeoutNanos;
            return true;
        }
    }

    /** Called when reload {@code id} marked its load dispatched but its navigation did not start. */
    void dispatchFailed(final long id, final Consumer<T> deliver) {
        synchronized (lock) {
            final Load load = loads.get(id);
            if (load != null && load.state == State.DISPATCHED) {
                load.state = State.DONE;
                settleLocked(deliver);
            }
        }
    }

    /** Whether a dispatched load's page has not started yet. */
    boolean isLoadOnItsWay() {
        synchronized (lock) {
            return anyDispatchedLocked();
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
            if (loads.isEmpty()) {
                return false;
            }
            for (final Load load : loads.values()) {
                if (load.state == State.DISPATCHED) {
                    load.state = State.DONE;
                }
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
     * Parks the plugin thread task of reload {@code id} while its load is PENDING or any load is
     * DISPATCHED. Returns false when it stopped at its deadline (its load is then DONE), else true.
     */
    boolean awaitPluginThreadRelease(final long id, final Consumer<T> deliver) {
        synchronized (lock) {
            while (true) {
                final Load load = loads.get(id);
                if (load == null || (load.state != State.PENDING && !anyDispatchedLocked())) {
                    return true;
                }
                final long remainingNanos = load.deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    load.state = State.DONE;
                    settleLocked(deliver);
                    return false;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(lock, remainingNanos);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    load.state = State.DONE;
                    settleLocked(deliver);
                    return false;
                }
            }
        }
    }

    private boolean anyDispatchedLocked() {
        for (final Load load : loads.values()) {
            if (load.state == State.DISPATCHED) {
                return true;
            }
        }
        return false;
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
