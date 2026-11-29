package ee.forgr.capacitor_updater;

import java.util.ArrayList;
import java.util.List;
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
 * the next page starts, so nothing new is sent to the outgoing page in that window.
 */
final class PageTransitionEventGate<T> {

    private final Object lock = new Object();
    private final List<T> held = new ArrayList<>();
    private boolean holding = false;
    private long holdId = NO_HOLD;
    private long lastHoldId = NO_HOLD;
    private CountDownLatch pluginThreadRelease = new CountDownLatch(0);

    /** Returned by {@link #hold} when a hold was already active, and by {@link #activeHold} when none is. */
    static final long NO_HOLD = 0L;

    /**
     * Starts a hold and returns its id, or {@link #NO_HOLD} when one was already active. Only the
     * id's owner can end the hold, so a caller that did not start it cannot release it.
     */
    long hold() {
        synchronized (lock) {
            if (holding) {
                return NO_HOLD;
            }
            holding = true;
            holdId = ++lastHoldId;
            pluginThreadRelease = new CountDownLatch(1);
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

    /** Blocks the caller until the hold opens or the timeout passes. Returns true when opened. */
    boolean awaitPluginThreadRelease(final long timeoutMs) {
        final CountDownLatch latch;
        synchronized (lock) {
            latch = pluginThreadRelease;
        }
        try {
            return latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Lets a parked plugin thread continue. Held events stay held until {@link #release}. */
    void openPluginThread(final long id) {
        synchronized (lock) {
            if (holding && holdId == id) {
                pluginThreadRelease.countDown();
            }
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
            holding = false;
            holdId = NO_HOLD;
            pluginThreadRelease.countDown();
            final List<T> pending = new ArrayList<>(held);
            held.clear();
            for (final T event : pending) {
                deliver.accept(event);
            }
            return true;
        }
    }
}
