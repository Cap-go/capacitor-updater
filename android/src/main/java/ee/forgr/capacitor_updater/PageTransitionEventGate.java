package ee.forgr.capacitor_updater;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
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
 * Every reload gets its own hold id. A reload that starts while another one holds takes the hold
 * over, so the hold lasts until the page of the latest reload starts. Only the latest reload's
 * id can end it, and a page start ends it only once that reload has dispatched its load.
 */
final class PageTransitionEventGate<T> {

    private final Object lock = new Object();
    private final List<T> held = new ArrayList<>();
    private boolean holding = false;
    private long holdId = NO_HOLD;
    private long lastHoldId = NO_HOLD;
    // First id of the current uninterrupted hold. Ids below it belong to a hold that already ended.
    private long firstHoldIdOfSession = NO_HOLD;
    // The active reload has dispatched its page load.
    private boolean ownerDispatched = false;
    // The page of the active reload has started.
    private boolean ownerPageStarted = false;
    // When the active reload stops parking the plugin thread (System.nanoTime).
    private long holdDeadlineNanos = 0L;
    // A reload that was taken over had dispatched a load whose page has not started yet.
    private boolean supersededDispatchPending = false;
    // Plugin thread tasks of reloads with a lower id stop parking: a page started after they dispatched.
    // Only a page start raises it within a hold, so a takeover never parks those tasks again.
    private long releasedBelowId = NO_HOLD;
    // Taken-over reloads that gave up before dispatching their load. Their plugin thread tasks
    // protect no page of their own and would hold back the newer reload's task queued behind them.
    private final Set<Long> cancelledIds = new HashSet<>();
    private CountDownLatch pluginThreadRelease = new CountDownLatch(0);

    /** Never returned by {@link #hold}. Returned by {@link #activeHold} and {@link #pageStarted} when nothing ends. */
    static final long NO_HOLD = 0L;

    /** Starts a hold, or takes over the active one, and returns this reload's id. */
    long hold() {
        return hold(0L);
    }

    /**
     * Starts a hold, or takes over the active one, and returns this reload's id. Plugin thread tasks
     * of reloads this one takes over stay parked until {@code timeoutMs} from now at most.
     */
    long hold(final long timeoutMs) {
        synchronized (lock) {
            if (holding) {
                // A taken-over page that already started is not on its way any more.
                supersededDispatchPending = supersededDispatchPending || (ownerDispatched && !ownerPageStarted);
            } else {
                holding = true;
                firstHoldIdOfSession = lastHoldId + 1;
                supersededDispatchPending = false;
                releasedBelowId = NO_HOLD;
                cancelledIds.clear();
            }
            holdId = ++lastHoldId;
            ownerDispatched = false;
            ownerPageStarted = false;
            holdDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
            if (pluginThreadRelease.getCount() == 0) {
                pluginThreadRelease = new CountDownLatch(1);
            }
            return holdId;
        }
    }

    boolean isHolding() {
        synchronized (lock) {
            return holding;
        }
    }

    /** The id of the active hold, or {@link #NO_HOLD}. */
    long activeHold() {
        synchronized (lock) {
            return holding ? holdId : NO_HOLD;
        }
    }

    /** Returns true when the event was held and must not be delivered by the caller. */
    boolean offer(final T event) {
        synchronized (lock) {
            if (!holding) {
                return false;
            }
            held.add(event);
            return true;
        }
    }

    /**
     * Holds the event, or delivers it at once when no hold is active. Delivery runs under the lock,
     * so a reload cannot start its hold, and then its load, while an event that found no hold is
     * still being handed to the outgoing page. Returns true when the event was held.
     */
    boolean offerOrDeliver(final T event, final Consumer<T> deliver) {
        synchronized (lock) {
            if (holding) {
                held.add(event);
                return true;
            }
            deliver.accept(event);
            return false;
        }
    }

    /**
     * Call right before the reload with this id dispatches its page load. A reload that was taken
     * over in this hold records that its page is on its way, without becoming the owner. Returns
     * false, and records nothing, when the hold of this id already ended: the caller must hold
     * again before it loads, or the load would run without a hold. It also returns false for a
     * taken-over reload when a page started after it was taken over. That load is newer than the
     * page that started, whose cleanup would otherwise end the hold before this load's page starts,
     * so the caller holds again and its own page start ends the hold.
     */
    boolean markDispatched(final long id) {
        synchronized (lock) {
            if (!holding || id < firstHoldIdOfSession || id > holdId) {
                return false;
            }
            if (holdId == id) {
                ownerDispatched = true;
            } else if (id < releasedBelowId) {
                return false;
            } else {
                supersededDispatchPending = true;
            }
            return true;
        }
    }

    /**
     * Blocks the plugin thread task scheduled by reload {@code id} until the hold opens or the
     * timeout passes. Returns at once when that reload's hold already ended, so a late task never
     * waits on a later hold. When a newer reload took this hold over, the task stays parked until
     * that reload's deadline, so calls queued behind it are not answered while the hold is still
     * active. Returns true when it did not time out.
     */
    boolean awaitPluginThreadRelease(final long id, final long timeoutMs) {
        long waitMs = Math.max(0L, timeoutMs);
        while (true) {
            final CountDownLatch latch;
            synchronized (lock) {
                if (isReleasedLocked(id)) {
                    return true;
                }
                latch = pluginThreadRelease;
            }
            final long waitStarted = System.nanoTime();
            final boolean released;
            try {
                released = latch.await(waitMs, TimeUnit.MILLISECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            synchronized (lock) {
                if (isReleasedLocked(id)) {
                    return true;
                }
                if (released) {
                    if (latch == pluginThreadRelease) {
                        return true;
                    }
                    // The latch was swapped to release only older reloads: keep this task parked.
                    waitMs -= TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStarted);
                    if (waitMs > 0) {
                        continue;
                    }
                }
                if (holdId == id) {
                    return false;
                }
                final long remainingMs = TimeUnit.NANOSECONDS.toMillis(holdDeadlineNanos - System.nanoTime());
                if (remainingMs <= 0) {
                    return false;
                }
                waitMs = remainingMs;
            }
        }
    }

    /**
     * Whether the plugin thread task of reload {@code id} stops parking. A taken-over reload that
     * gave up before dispatching stops parking unless a dispatched load's page is still on its
     * way: the task then keeps protecting that load's outgoing page until a page start opens it.
     */
    private boolean isReleasedLocked(final long id) {
        if (!holding || id < firstHoldIdOfSession || id < releasedBelowId) {
            return true;
        }
        return cancelledIds.contains(id) && !ownerDispatched && !supersededDispatchPending;
    }

    /**
     * Called when a page starts. Returns the id of the hold this page ends and lets parked plugin
     * threads continue, or returns {@link #NO_HOLD} when the latest reload has not dispatched yet.
     * Held events stay held until {@link #release}.
     */
    long pageStarted() {
        synchronized (lock) {
            if (!holding) {
                return NO_HOLD;
            }
            if (!ownerDispatched) {
                // The page of a reload that was taken over. The latest reload is still coming, and
                // its own plugin thread task still parks once it runs. The tasks of the reloads it
                // took over stop parking: their outgoing page is gone, and the latest reload's task
                // is queued behind them, so keeping them parked would hold back its load.
                supersededDispatchPending = false;
                releasedBelowId = Math.max(releasedBelowId, holdId);
                final CountDownLatch outgoing = pluginThreadRelease;
                pluginThreadRelease = new CountDownLatch(1);
                outgoing.countDown();
                return NO_HOLD;
            }
            ownerPageStarted = true;
            // Kept across a takeover: a newer reload installs a new latch, and a task of this or an
            // earlier reload that checks the gate afterwards must not park on it.
            releasedBelowId = Math.max(releasedBelowId, holdId + 1);
            pluginThreadRelease.countDown();
            return holdId;
        }
    }

    /**
     * Called when reload {@code id} gives up before dispatching its load. Ends the hold, unless a
     * taken-over reload's page is still on its way, in which case that page start ends it. When a
     * newer reload took this one over, the hold stays, and this reload's plugin thread task stops
     * parking unless a dispatched load's page is still on its way.
     */
    boolean releaseUndispatched(final long id, final Consumer<T> deliver) {
        synchronized (lock) {
            if (!holding || id < firstHoldIdOfSession || id > holdId) {
                return false;
            }
            if (holdId != id) {
                cancelledIds.add(id);
                if (!ownerDispatched && !supersededDispatchPending) {
                    // Wake the parked tasks: this reload's task returns, the others park again.
                    final CountDownLatch outgoing = pluginThreadRelease;
                    pluginThreadRelease = new CountDownLatch(1);
                    outgoing.countDown();
                }
                return false;
            }
            if (supersededDispatchPending) {
                ownerDispatched = true;
                supersededDispatchPending = false;
                return false;
            }
            return endHoldLocked(deliver);
        }
    }

    /**
     * Ends the hold and delivers held events in order. Delivery runs under the lock so an event
     * offered concurrently is delivered after the held ones. Does nothing unless {@code id} is the
     * active hold, so a stale or foreign id cannot end a later hold. Returns true when it ended it.
     */
    boolean release(final long id, final Consumer<T> deliver) {
        synchronized (lock) {
            if (!holding || holdId != id) {
                return false;
            }
            return endHoldLocked(deliver);
        }
    }

    private boolean endHoldLocked(final Consumer<T> deliver) {
        holding = false;
        holdId = NO_HOLD;
        ownerDispatched = false;
        ownerPageStarted = false;
        supersededDispatchPending = false;
        releasedBelowId = NO_HOLD;
        cancelledIds.clear();
        pluginThreadRelease.countDown();
        final List<T> pending = new ArrayList<>(held);
        held.clear();
        for (final T event : pending) {
            deliver.accept(event);
        }
        return true;
    }
}
