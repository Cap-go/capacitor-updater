/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import com.getcapacitor.BridgeActivity;

/**
 * No-op factory compiled when shakeMenu and allowShakeChannelSelector are not
 * enabled in capacitor.config before running `cap sync`.
 */
final class ShakeMenuFactory {

    private ShakeMenuFactory() {}

    static boolean isSupported() {
        return false;
    }

    static ShakeMenuController create(CapacitorUpdaterPlugin plugin, BridgeActivity activity, Logger logger, String gesture) {
        if (logger != null) {
            logger.info(
                "Shake menu native code is excluded; enable shakeMenu or allowShakeChannelSelector in capacitor.config and run cap sync."
            );
        }
        return new ShakeMenuController() {
            @Override
            public boolean usesGesture(String requestedGesture) {
                return true;
            }

            @Override
            public void stop() {
                // No-op when shake menu native code is excluded.
            }
        };
    }
}
