/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.ProcessLifecycleInitializer;
import androidx.lifecycle.ProcessLifecycleOwner;
import androidx.startup.AppInitializer;

/**
 * Observes app-level lifecycle events using ProcessLifecycleOwner.
 * This provides reliable detection of when the entire app (not just an activity)
 * moves to foreground or background.
 *
 * Unlike activity lifecycle callbacks, this won't trigger false positives when:
 * - Opening a native camera view
 * - Opening share sheets
 * - Any other native activity overlays within the app
 *
 * The ON_STOP event is dispatched with a ~700ms delay after the last activity
 * passes through onStop(), which helps avoid false triggers during configuration
 * changes or quick activity transitions.
 */
public class AppLifecycleObserver implements DefaultLifecycleObserver {

    public interface AppLifecycleListener {
        void onAppMovedToForeground();
        void onAppMovedToBackground();
    }

    private final AppLifecycleListener listener;
    private final Logger logger;
    private volatile boolean isRegistered = false;
    private volatile boolean attachedToLifecycle = false;

    public AppLifecycleObserver(AppLifecycleListener listener, Logger logger) {
        this.listener = listener;
        this.logger = logger;
    }

    public boolean isRegistered() {
        return isRegistered;
    }

    public void register(Context context) {
        if (isRegistered) {
            return;
        }
        if (context == null) {
            logger.error("Cannot register AppLifecycleObserver without context");
            return;
        }
        // get()/addObserver() succeed even when ProcessLifecycleOwner.init() never ran.
        // Initialize first; if that fails, leave isRegistered false so activity fallback runs.
        try {
            AppInitializer.getInstance(context.getApplicationContext()).initializeComponent(ProcessLifecycleInitializer.class);
        } catch (Exception e) {
            logger.error("Failed to initialize ProcessLifecycleOwner: " + e.getMessage());
            return;
        }
        if (!addObserver()) {
            logger.error("Failed to register AppLifecycleObserver with ProcessLifecycleOwner");
        }
    }

    private boolean addObserver() {
        attachedToLifecycle = false;
        try {
            isRegistered = true;
            ProcessLifecycleOwner.get().getLifecycle().addObserver(this);
            attachedToLifecycle = true;
        } catch (Exception e) {
            if (!attachedToLifecycle) {
                isRegistered = false;
                try {
                    logger.error("Failed to add AppLifecycleObserver: " + e.getMessage());
                } catch (Exception ignored) {
                    // Preserve false registration state if logging fails.
                }
                return false;
            }
            try {
                logger.error("AppLifecycleObserver registered, but initial lifecycle callback failed: " + e.getMessage());
            } catch (Exception ignored) {
                // Observer is already attached; keep isRegistered true.
            }
            return true;
        }
        try {
            logger.info("AppLifecycleObserver registered with ProcessLifecycleOwner");
        } catch (Exception ignored) {
            // Observer is already attached; keep isRegistered true.
        }
        return true;
    }

    public void unregister() {
        if (!isRegistered) {
            return;
        }
        try {
            ProcessLifecycleOwner.get().getLifecycle().removeObserver(this);
            isRegistered = false;
            attachedToLifecycle = false;
            logger.info("AppLifecycleObserver unregistered from ProcessLifecycleOwner");
        } catch (Exception e) {
            logger.error("Failed to unregister AppLifecycleObserver: " + e.getMessage());
        }
    }

    @Override
    public void onStart(@NonNull LifecycleOwner owner) {
        attachedToLifecycle = true;
        // App moved to foreground (at least one activity is visible)
        try {
            logger.info("ProcessLifecycleOwner: App moved to foreground");
        } catch (Exception ignored) {
            // Keep LifecycleRegistry dispatch intact if logging fails.
        }
        if (listener != null) {
            try {
                listener.onAppMovedToForeground();
            } catch (Exception e) {
                try {
                    logger.error("Foreground listener failed: " + e.getMessage());
                } catch (Exception ignored) {
                    // Keep LifecycleRegistry dispatch intact if logging fails.
                }
            }
        }
    }

    @Override
    public void onStop(@NonNull LifecycleOwner owner) {
        // App moved to background (no activities are visible)
        // Note: This is called with a ~700ms delay to avoid false triggers
        try {
            logger.info("ProcessLifecycleOwner: App moved to background");
        } catch (Exception ignored) {
            // Keep LifecycleRegistry dispatch intact if logging fails.
        }
        if (listener != null) {
            try {
                listener.onAppMovedToBackground();
            } catch (Exception e) {
                try {
                    logger.error("Background listener failed: " + e.getMessage());
                } catch (Exception ignored) {
                    // Keep LifecycleRegistry dispatch intact if logging fails.
                }
            }
        }
    }
}
