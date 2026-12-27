/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import java.io.ByteArrayInputStream;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Platform services the Rust engine calls back into (from any thread): persistence, logs, events,
 * plugin hooks (WebView, splash screen, dialogs) and TLS trust.
 */
abstract class CapgoEngineHost {

    abstract void log(int level, String message);

    /** Stored value, or {@code defaultValue} when absent. */
    abstract String kvGet(String key, String defaultValue);

    abstract boolean kvContains(String key);

    /** {@code value == null} removes the key. Must be durable (commit). */
    abstract void kvSet(String key, String value);

    /** JSON array of every persisted key. */
    abstract String kvKeysJson();

    abstract void emit(String event, String payloadJson);

    /**
     * Plugin hook ({@code core/src/engine/plugin/mod.rs} {@code hooks}): returns a JSON reply or {@code null} when
     * the hook is not handled. Called from engine threads and from the thread running an engine operation.
     */
    String hook(String name, String payloadJson) {
        return null;
    }

    /** Gate before a download touches disk; null to proceed, else the reason to refuse. */
    String beforeDownload() {
        return null;
    }

    void willSwitchBundle(String path) {}

    boolean cancelVersionDownload(String version) {
        return true;
    }

    void cancelAllDownloads() {}

    /**
     * Sends one engine request through the platform network stack ({@code http_request} in
     * {@code core/include/capgo_updater_core.h}). {@code headersJson} is a JSON array of {@code [name, value]} pairs,
     * {@code body} may be null, {@code timeoutMs} is an idle timeout. With {@code bodyPath == null} the body goes to
     * {@link CapgoCoreNative#httpData}; otherwise, once {@link CapgoCoreNative#httpHead} accepted the head, it is
     * appended to that file and reported with {@link CapgoCoreNative#httpProgress}. Every sink call happens on the
     * calling thread before this returns; redirects are reported, never followed.
     *
     * @return {@code {"protocol": ...}} when the response was delivered, {@code {"error": kind, "message": ...}} when
     *     it failed, or {@code null} when nothing was sent (the engine then uses its own HTTP/1.1 client).
     */
    String httpRequest(
        final String method,
        final String url,
        final String headersJson,
        final byte[] body,
        final long timeoutMs,
        final String bodyPath,
        final long sink
    ) {
        return null;
    }

    /**
     * Verifies a server chain (DER, leaf first) with the platform trust store (network security config, user CAs).
     * The engine verifies the host name. Returns {@code null} when trusted, else the reason.
     */
    String verifyServerCertificate(byte[][] chain, String serverName) {
        try {
            final CertificateFactory factory = CertificateFactory.getInstance("X.509");
            final X509Certificate[] certificates = new X509Certificate[chain.length];
            for (int index = 0; index < chain.length; index++) {
                certificates[index] = (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(chain[index]));
            }
            final TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagerFactory.init((KeyStore) null);
            for (final TrustManager trustManager : trustManagerFactory.getTrustManagers()) {
                if (trustManager instanceof X509TrustManager) {
                    checkServerTrusted((X509TrustManager) trustManager, certificates, serverName);
                    return null;
                }
            }
            return "No X509TrustManager available";
        } catch (Exception e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    /** Key exchange the server's leaf key implies, as a TLS stack would pass it. */
    static String authType(final X509Certificate leaf) {
        final String algorithm = leaf.getPublicKey().getAlgorithm();
        if ("EC".equals(algorithm)) {
            return "ECDHE_ECDSA";
        }
        if ("RSA".equals(algorithm)) {
            return "ECDHE_RSA";
        }
        return "GENERIC";
    }

    private static void checkServerTrusted(
        final X509TrustManager trustManager,
        final X509Certificate[] chain,
        final String host
    ) throws Exception {
        final String authType = authType(chain[0]);
        try {
            // Android: honours network security config (per-domain pins, user CAs).
            final Class<?> extensions = Class.forName("android.net.http.X509TrustManagerExtensions");
            final Object instance = extensions.getConstructor(X509TrustManager.class).newInstance(trustManager);
            @SuppressWarnings("unchecked")
            final List<X509Certificate> ignored = (List<X509Certificate>) extensions
                .getMethod("checkServerTrusted", X509Certificate[].class, String.class, String.class)
                .invoke(instance, chain, authType, host);
        } catch (ClassNotFoundException | NoSuchMethodException e) {
            trustManager.checkServerTrusted(chain, authType);
        } catch (java.lang.reflect.InvocationTargetException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }
}
