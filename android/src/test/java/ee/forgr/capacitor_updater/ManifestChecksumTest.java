package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertThrows;

import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ManifestChecksumTest {

    @Test
    public void verifiesCliVectorsAndLegacyPolicy() throws Exception {
        String key =
            "-----BEGIN RSA PUBLIC KEY-----\nMIIBCgKCAQEApeIksvLiCHRlEOxfkQ1HQ9ooU9Mr7rpMs2sRWtGoeMCwSL5NUjbo\nNXsIgHRGTfUlq0QDXdejLX6Qr1c84x4T86+uijoqHMRShFxap/WVcVLNrMWgAoQP\nk/g30q58EGY4v5dfQ4pVfMMJtKt0LUoWKjGUtXQ5gUgT0RwwfiB65e7+sdaQFdk9\n70GDNvzbqt8MdgGycLuE2+Qn3MO3EV5fN3ZR8dM21ED2P+5emWRzVLi0l41PORZc\n8FAX4SZEHmD5+zaH+VaboF6fTy0LD8msNpAXBu7Z2a6RSitHL+8ByanhKbe+Ud+b\nTbx9SLxO3S63C1DM74PRjavG87qUnNz+pQIDAQAB\n-----END RSA PUBLIC KEY-----";
        String signed =
            "lLeXuzKbC4Gz+YKnt2ocUz4JZ7Y8IG6VsAdqkHWe6s8rTsfVohH9xQTQ4GJZKr+T3n884ri1NiRXydil845m/VQ0s5dq+F4FCpRlBj4H0I7/XUr3An39geUhDFMk/7gnJAMqqDRXcoY+MGtUdDLMsmuDCvRG9aq+e1j2Yxn0TpW0qH4JZAJJ/vWMMTFQJ+m5CafAilJPerjz9oOSaDyoqFZ00N7iATd3xm2UL3vWaunlvmAXpj6WNCtURz1Dej2G/FWFxcO53PjYMd78tJAMXS1l8ypQ8rNWisVjaCJ9wMs2iNEvVWXSpbH/bX7IejzKOHPv2M+PnxYDrLjefSoawA==";
        String digest = "14e626e3afa798346fbdb0d303f51e301e1a2ad167fda6be3bbcdbd5998962e1";
        JSONArray entries = new JSONArray()
            .put(new JSONObject().put("file_name", "index.html").put("file_hash", "def"))
            .put(new JSONObject().put("file_name", "é/a.js").put("file_hash", "abc"));
        ManifestChecksum.verify("1.2.3", entries, digest, "", true);
        ManifestChecksum.verify("1.2.3", entries, signed, key, true);
        ManifestChecksum.verify("1.2.3", entries, null, key, false);
        ManifestChecksum.verify("1.2.3", null, null, key, true);
        ManifestChecksum.verify("1.2.3", entries, JSONObject.NULL, key, false);
        ManifestChecksum.verify("1.2.3", null, JSONObject.NULL, key, true);
        assertThrows(IOException.class, () -> ManifestChecksum.verify("1.2.3", entries, JSONObject.NULL, key, true));
        assertThrows(IOException.class, () -> ManifestChecksum.verify("1.2.3", entries, false, key, false));
        assertThrows(IOException.class, () -> ManifestChecksum.verify("1.2.3", entries, null, key, true));
        assertThrows(IOException.class, () -> ManifestChecksum.verify("1.2.3", entries, digest, key, false));
        assertThrows(IOException.class, () -> ManifestChecksum.verify("1.2.4", entries, signed, key, false));
        entries.getJSONObject(0).put("file_name", "new.html");
        assertThrows(IOException.class, () -> ManifestChecksum.verify("1.2.3", entries, digest, "", false));
        entries.getJSONObject(0).put("file_name", "index.html").put("file_hash", "other");
        assertThrows(IOException.class, () -> ManifestChecksum.verify("1.2.3", entries, signed, key, false));
    }
}
