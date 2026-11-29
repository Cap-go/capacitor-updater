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
    private CountDownLatch pluginThreadRelease = new CountDownLatch(0);

    /** Returns true when this call started a new hold, false when one was already active. */
    boolean hold() {
        synchronized (lock) {
            if (holding) {
                return false;
            }
            holding = true;
            pluginThreadRelease = new CountDownLatch(1);
            return true;
        }
    }

    boolean isHolding() {
        synchronized (lock) {
            return holding;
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
    void openPluginThread() {
        synchronized (lock) {
            pluginThreadRelease.countDown();
        }
    }

    /**
     * Ends the hold and delivers held events in order. Delivery runs under the lock so an event
     * offered concurrently is delivered after the held ones.
     */
    void release(final Consumer<T> deliver) {
        synchronized (lock) {
            holding = false;
            pluginThreadRelease.countDown();
            final List<T> pending = new ArrayList<>(held);
            held.clear();
            for (final T event : pending) {
                deliver.accept(event);
            }
        }
    }
}
