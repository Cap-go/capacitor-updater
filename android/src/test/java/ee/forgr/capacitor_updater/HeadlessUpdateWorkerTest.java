/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class HeadlessUpdateWorkerTest {

    @Test
    public void uniqueWorkNameIsStable() {
        assertEquals("capacitor_updater_headless_update_check", HeadlessUpdateWorker.UNIQUE_WORK_NAME);
    }

    @Test
    public void runHandsOverWhenPluginLoaded() throws Exception {
        final java.lang.reflect.Field loaded = CapacitorUpdaterPlugin.class.getDeclaredField("INSTANCE_LOADED");
        loaded.setAccessible(true);
        final java.util.concurrent.atomic.AtomicBoolean flag = (java.util.concurrent.atomic.AtomicBoolean) loaded.get(null);
        assertNotNull(flag);
        flag.set(true);
        try {
            final String status = HeadlessUpdateWorker.run(
                RuntimeEnvironment.getApplication(),
                new Logger("CapgoUpdaterTest", new Logger.Options(false))
            );
            assertEquals("handed_over", status);
        } finally {
            flag.set(false);
        }
    }

    @Test
    public void runFailsGracefullyWhenNativeCoreUnavailable() throws Exception {
        CapgoCoreNative.setLoadErrorForTesting(new UnsatisfiedLinkError("simulated missing .so"));
        try {
            final String status = HeadlessUpdateWorker.run(
                RuntimeEnvironment.getApplication(),
                new Logger("CapgoUpdaterTest", new Logger.Options(false))
            );
            assertEquals("failed", status);
        } finally {
            CapgoCoreNative.setLoadErrorForTesting(null);
        }
    }
}
