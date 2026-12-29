package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class NativeContractTest {

    private static JSONObject contract() {
        try {
            return new JSONObject(new String(Files.readAllBytes(contractFile()), StandardCharsets.UTF_8));
        } catch (Exception error) {
            throw new AssertionError("Unable to load native contract fixture", error);
        }
    }

    private static Path contractFile() throws IOException {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            Path candidate = current.resolve("native-contract-tests/core.json");
            if (Files.exists(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IOException("native-contract-tests/core.json not found");
    }

    private static String nullableString(final JSONObject object, final String key) throws Exception {
        if (!object.has(key) || object.isNull(key)) {
            return null;
        }
        return object.getString(key);
    }

    @Test
    public void periodCheckDelayMatchesNativeContract() throws Exception {
        JSONArray cases = contract().getJSONArray("periodCheckDelay");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject testCase = cases.getJSONObject(index);
            String id = testCase.getString("id");
            int seconds = testCase.getJSONObject("input").getInt("seconds");
            int expected = testCase.getJSONObject("expect").getInt("normalizedSeconds");

            assertEquals(id, expected, CapacitorUpdaterPlugin.normalizedPeriodCheckDelaySeconds(seconds));
        }
    }

    @Test
    public void autoUpdateModeMatchesNativeContract() throws Exception {
        JSONArray cases = contract().getJSONArray("autoUpdateMode");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject testCase = cases.getJSONObject(index);
            String id = testCase.getString("id");
            String mode = testCase.getJSONObject("input").getString("mode");
            JSONObject expect = testCase.getJSONObject("expect");
            String normalizedMode = CapacitorUpdaterPlugin.normalizedAutoUpdateMode(mode);

            assertEquals(id, expect.getString("mode"), normalizedMode);
            assertEquals(id, expect.getBoolean("enabled"), CapacitorUpdaterPlugin.isAutoUpdateModeEnabled(normalizedMode));
            assertEquals(
                id,
                expect.getString("directUpdateMode"),
                CapacitorUpdaterPlugin.directUpdateModeForAutoUpdateMode(normalizedMode)
            );
            assertEquals(id, expect.getBoolean("setNextBundle"), CapacitorUpdaterPlugin.shouldAutoUpdateModeSetNextBundle(normalizedMode));
        }
    }

    @Test
    public void onLaunchDirectUpdateConsumptionMatchesNativeContract() throws Exception {
        JSONArray cases = contract().getJSONArray("onLaunchDirectUpdateConsumption");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject testCase = cases.getJSONObject(index);
            String id = testCase.getString("id");
            JSONObject input = testCase.getJSONObject("input");
            boolean expected = testCase.getJSONObject("expect").getBoolean("consume");

            assertEquals(
                id,
                expected,
                CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate(input.getString("mode"), input.getBoolean("plannedDirectUpdate"))
            );
        }
    }

    @Test
    public void updateResponseKindMatchesNativeContract() throws Exception {
        JSONArray cases = contract().getJSONArray("updateResponseKind");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject testCase = cases.getJSONObject(index);
            String id = testCase.getString("id");
            String kind = nullableString(testCase.getJSONObject("input"), "kind");
            String expected = testCase.getJSONObject("expect").getString("kind");

            assertEquals(id, expected, CapacitorUpdaterPlugin.normalizedUpdateResponseKind(kind));
        }
    }

    private static String orderName(final int comparison) {
        if (comparison == Integer.MIN_VALUE) {
            return "unparseable";
        }
        if (comparison < 0) {
            return "below";
        }
        return comparison == 0 ? "same" : "above";
    }

    /** Expected values for Android: {@code expect}, overridden by {@code platformExpect.android} where v8 platforms differ. */
    private static JSONObject platformExpect(final JSONObject testCase) throws Exception {
        JSONObject expect = testCase.getJSONObject("expect");
        JSONObject overrides = testCase.optJSONObject("platformExpect");
        JSONObject android = overrides == null ? null : overrides.optJSONObject("android");
        return android == null ? expect : android;
    }

    /** Silent updater whose stats calls stay local (no prefs or network in unit tests). */
    private static CapgoUpdater contractUpdater() {
        return new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(final String action) {}

            @Override
            public void sendStats(final String action, final String versionName) {}
        };
    }

    @Test
    public void builtinMinimumMatchesNativeContract() throws Exception {
        JSONArray cases = contract().getJSONArray("builtinMinimum");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject testCase = cases.getJSONObject(index);
            String id = testCase.getString("id");
            JSONObject input = testCase.getJSONObject("input");
            JSONObject expect = platformExpect(testCase);
            String order = orderName(
                CapgoUpdater.compareCoreVersionStrings(input.getString("bundleVersion"), input.getString("nativeVersion"))
            );
            CapgoUpdater updater = contractUpdater();
            updater.builtinMinimum = input.getBoolean("builtinMinimum");
            updater.versionBuild = input.getString("nativeVersion");
            boolean blocked;
            try {
                updater.requireVersionNotBelowBuiltin(input.getString("bundleVersion"));
                blocked = false;
            } catch (IOException error) {
                blocked = true;
            }

            assertEquals(id, expect.getString("order"), order);
            assertEquals(id, expect.getBoolean("blocked"), blocked);
        }
    }

    @Test
    public void httpsOnlyMatchesNativeContract() throws Exception {
        JSONArray cases = contract().getJSONArray("httpsOnly");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject testCase = cases.getJSONObject(index);
            String id = testCase.getString("id");
            JSONObject input = testCase.getJSONObject("input");
            CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
            updater.httpsOnly = input.getBoolean("httpsOnly");
            boolean allowed;
            try {
                updater.requireHttpsUrls(input.getString("url"), null);
                allowed = true;
            } catch (IOException error) {
                allowed = false;
            }

            assertEquals(id, testCase.getJSONObject("expect").getBoolean("allowed"), allowed);
        }
    }

    @Test
    public void sessionKeyRequiredMatchesNativeContract() throws Exception {
        JSONArray cases = contract().getJSONArray("sessionKeyRequired");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject testCase = cases.getJSONObject(index);
            String id = testCase.getString("id");
            JSONObject input = testCase.getJSONObject("input");
            JSONObject expect = testCase.getJSONObject("expect");
            boolean valid = CryptoCipher.isValidSessionKey(input.getString("sessionKey"));
            CapgoUpdater updater = contractUpdater();
            // The gate only checks presence; a placeholder avoids needing a real RSA key here.
            updater.publicKey = input.getBoolean("publicKeyPresent") ? "contract-public-key" : "";
            boolean required;
            try {
                updater.requireSessionKeyForEncryptedUpdate(input.getString("sessionKey"));
                required = false;
            } catch (IOException error) {
                required = true;
            }

            assertEquals(id, expect.getBoolean("sessionKeyValid"), valid);
            assertEquals(id, expect.getBoolean("required"), required);
        }
    }

    @Test
    public void checksumDigestMatchesNativeContract() throws Exception {
        JSONArray cases = contract().getJSONArray("checksumDigest");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject testCase = cases.getJSONObject(index);
            String id = testCase.getString("id");
            Path file = Files.createTempFile("native-contract-checksum", ".bin");
            try {
                Files.write(file, testCase.getJSONObject("input").getString("content").getBytes(StandardCharsets.UTF_8));
                assertEquals(id, testCase.getJSONObject("expect").getString("sha256"), CryptoCipher.calcChecksumOrThrow(file.toFile()));
            } finally {
                Files.deleteIfExists(file);
            }
        }
    }

    @Test
    public void allowSetDefaultChannelMatchesNativeContract() throws Exception {
        JSONArray cases = contract().getJSONArray("allowSetDefaultChannel");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject testCase = cases.getJSONObject(index);
            String id = testCase.getString("id");
            JSONObject input = testCase.getJSONObject("input");
            JSONObject expect = testCase.getJSONObject("expect");
            CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
            AtomicReference<Map<String, Object>> response = new AtomicReference<>();
            boolean allow = input.getBoolean("allowSetDefaultChannel");
            String operation = input.getString("operation");
            if ("set".equals(operation)) {
                updater.setChannel(input.getString("channel"), null, "CapacitorUpdater.defaultChannel", allow, "", response::set);
            } else if ("unset".equals(operation)) {
                updater.unsetChannel(null, "CapacitorUpdater.defaultChannel", "", allow, response::set);
            } else {
                fail(id + ": unknown operation " + operation);
            }

            assertNotNull(id, response.get());
            assertEquals(id, expect.getString("error"), response.get().get("error"));
            assertEquals(id, expect.getString("message"), response.get().get("message"));
        }
    }
}
