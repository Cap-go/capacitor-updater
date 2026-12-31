package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

public class BundleDownloadSizeTest {

    private final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
        @Override
        public BundleInfo getCurrentBundle() {
            return mock(BundleInfo.class);
        }
    };

    @Test
    public void unavailableSizeCopiesEveryEntryWithoutChangingTheManifest() throws Exception {
        JSONObject flat = new JSONObject()
            .put("file_name", "assets/雪\".js")
            .put("extra", "kept")
            .put("file_hash", JSONObject.NULL)
            .put("error", "old");
        JSONObject nested = new JSONObject().put("metadata", new JSONArray().put(new JSONObject().put("size", 42))).put("flag", true);
        JSONArray manifest = new JSONArray().put(flat).put(nested).put(flat);
        String original = manifest.toString();

        JSONObject result = updater.getBundleDownloadSize("invalid", "1", manifest);

        assertEquals(0, result.getInt("totalSize"));
        assertEquals(0, result.getInt("knownFiles"));
        assertEquals(3, result.getInt("unknownFiles"));
        JSONArray files = result.getJSONArray("files");
        assertEquals(3, files.length());
        for (int i = 0; i < files.length(); i++) {
            assertEquals("invalid_url", files.getJSONObject(i).getString("error"));
        }
        JSONObject first = files.getJSONObject(0);
        assertEquals(flat.getString("file_name"), first.getString("file_name"));
        assertSame(JSONObject.NULL, first.get("file_hash"));
        assertEquals("kept", first.getString("extra"));
        first.remove("extra");
        assertEquals("kept", files.getJSONObject(2).getString("extra"));
        assertTrue(files.getJSONObject(1).getBoolean("flag"));
        JSONObject metadata = files.getJSONObject(1).getJSONArray("metadata").getJSONObject(0);
        assertEquals(42, metadata.getInt("size"));
        metadata.put("size", 0);
        assertEquals(original, manifest.toString());
    }

    @Test(expected = JSONException.class)
    public void unavailableSizeRejectsNonObjectEntries() throws Exception {
        updater.getBundleDownloadSize("invalid", "1", new JSONArray().put("bad entry"));
    }
}
