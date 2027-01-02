package ee.forgr.capacitor_updater;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import org.json.JSONArray;
import org.json.JSONObject;

final class ManifestChecksum {

    private ManifestChecksum() {}

    private static String digest(String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return CryptoCipher.sha256Hex(bytes, 0, bytes.length);
    }

    static void verify(String version, JSONArray manifest, Object checksum, String publicKey, boolean required) throws IOException {
        if ((checksum == null || checksum == JSONObject.NULL) && (!required || manifest == null || manifest.length() == 0)) {
            return;
        }
        if (!(checksum instanceof String expected) || manifest == null || manifest.length() == 0 || version == null) {
            throw new IOException("Missing or invalid manifest checksum");
        }
        // Fixed-width UTF-8 digests preserve path/hash pairs and duplicate entries across database reordering.
        ArrayList<String> leaves = new ArrayList<>(manifest.length());
        for (int i = 0; i < manifest.length(); i++) {
            JSONObject entry = manifest.optJSONObject(i);
            if (entry == null || !(entry.opt("file_name") instanceof String path) || !(entry.opt("file_hash") instanceof String hash)) {
                throw new IOException("Invalid manifest entry");
            }
            leaves.add(digest(path) + digest(hash));
        }
        Collections.sort(leaves);
        String message = "capgo-manifest-v1\n" + digest(version) + String.join("", leaves);
        if (publicKey == null || publicKey.isEmpty()) {
            if (digest(message).equals(expected)) {
                return;
            }
        } else {
            try {
                Signature verifier = Signature.getInstance("SHA256withRSA");
                verifier.initVerify(CryptoCipher.stringToPublicKey(publicKey));
                verifier.update(message.getBytes(StandardCharsets.UTF_8));
                if (verifier.verify(Base64.getDecoder().decode(expected))) {
                    return;
                }
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                throw new IOException("Invalid manifest signature", e);
            }
        }
        throw new IOException("Manifest checksum mismatch");
    }
}
