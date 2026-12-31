/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

public interface ShakeMenuController {
    boolean usesGesture(String gesture);

    default void pause() {}

    default void resume() {}

    void stop();
}
