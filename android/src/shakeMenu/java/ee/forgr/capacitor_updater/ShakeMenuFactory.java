/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import com.getcapacitor.BridgeActivity;

final class ShakeMenuFactory {

    private ShakeMenuFactory() {}

    static boolean isSupported() {
        return true;
    }

    static ShakeMenuController create(CapacitorUpdaterPlugin plugin, BridgeActivity activity, Logger logger, String gesture) {
        return new ShakeMenu(plugin, activity, logger, gesture);
    }
}
