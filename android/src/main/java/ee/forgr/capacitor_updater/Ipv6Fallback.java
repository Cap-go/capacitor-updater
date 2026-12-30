package ee.forgr.capacitor_updater;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;

/**
 * OkHttp 4 connects to one address at a time and forgets connect timeouts, so with a broken IPv6 route every new
 * connection waits one full connect timeout per IPv6 address before it tries IPv4.
 *
 * <p>This only watches and reorders. Once a call has seen IPv6 time out and IPv4 work for the same host, new
 * connections to any host try one IPv4 address first. It never opens, shortens or aborts a connect, and never adds,
 * repeats or drops an address.
 */
final class Ipv6Fallback implements Dns, EventListener.Factory {

    static final long REMEMBER_MS = 10 * 60_000L;
    // A slower IPv4 TCP connect is not worth preferring. TLS time is left out: the first one is slow on a busy device.
    static final int QUICK_MS = 2_000;

    private final Dns dns;
    private final LongSupplier clockMs;
    // For REMEMBER_MS after decidedMs: IPv4 first, or (after IPv4 disappointed) DNS order whatever is seen.
    private boolean ipv4First;
    private long decidedMs;

    Ipv6Fallback(Dns dns, LongSupplier clockMs) {
        this.dns = dns;
        this.clockMs = clockMs;
    }

    /** Sets the client's only event listener factory. */
    static OkHttpClient.Builder install(OkHttpClient.Builder builder) {
        if (okHttpRacesAddresses()) {
            return builder;
        }
        // Wall clock: nanoTime stops in deep sleep.
        Ipv6Fallback fallback = new Ipv6Fallback(Dns.SYSTEM, System::currentTimeMillis);
        return builder.dns(fallback).eventListenerFactory(fallback);
    }

    /** OkHttp 5 (selected through the app's okhttpVersion) already falls back after 250 ms: leave it alone. */
    static boolean okHttpRacesAddresses() {
        try {
            OkHttpClient.class.getMethod("fastFallback");
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    @Override
    public List<InetAddress> lookup(String host) throws UnknownHostException {
        List<InetAddress> addresses = dns.lookup(host);
        if (addresses.isEmpty() || !(addresses.get(0) instanceof Inet6Address) || !prefersIpv4()) {
            return addresses;
        }
        for (int i = 1; i < addresses.size(); i++) {
            if (addresses.get(i) instanceof Inet4Address) {
                // Only one, so that IPv6 is next if IPv4 is the broken one now.
                List<InetAddress> reordered = new ArrayList<>(addresses);
                reordered.add(0, reordered.remove(i));
                return reordered;
            }
        }
        return addresses;
    }

    private boolean isDecided() {
        long ageMs = clockMs.getAsLong() - decidedMs;
        // Negative after the clock was set back.
        return ageMs >= 0 && ageMs < REMEMBER_MS;
    }

    private void decide(boolean ipv4First) {
        this.ipv4First = ipv4First;
        decidedMs = clockMs.getAsLong();
    }

    synchronized boolean prefersIpv4() {
        return ipv4First && isDecided();
    }

    private synchronized void preferIpv4() {
        if (!isDecided()) {
            decide(true);
        }
    }

    /** Also ignores new evidence for a while, so a mix of broken hosts cannot make calls pay for this repeatedly. */
    private synchronized void stopPreferringIpv4() {
        if (prefersIpv4()) {
            decide(false);
        }
    }

    @Override
    public EventListener create(Call call) {
        return new Watcher();
    }

    /** What one call saw. */
    private final class Watcher extends EventListener {

        private long startedMs;
        private long tcpMs;
        private String silentIpv6Host;
        private boolean usedIpv4;

        @Override
        public void connectStart(Call call, InetSocketAddress address, Proxy proxy) {
            startedMs = clockMs.getAsLong();
            tcpMs = -1;
        }

        @Override
        public void secureConnectStart(Call call) {
            tcpMs = clockMs.getAsLong() - startedMs;
        }

        @Override
        public void connectFailed(Call call, InetSocketAddress address, Proxy proxy, Protocol protocol, IOException e) {
            if (address.getAddress() instanceof Inet4Address) {
                stopPreferringIpv4();
            } else if (tcpMs < 0 && e instanceof SocketTimeoutException && proxy.type() == Proxy.Type.DIRECT) {
                silentIpv6Host = address.getHostString();
            }
        }

        @Override
        public void connectEnd(Call call, InetSocketAddress address, Proxy proxy, Protocol protocol) {
            usedIpv4 = address.getAddress() instanceof Inet4Address;
            if (usedIpv4) {
                // Without TLS the connect ends here.
                if ((tcpMs < 0 ? clockMs.getAsLong() - startedMs : tcpMs) > QUICK_MS) {
                    stopPreferringIpv4();
                } else if (address.getHostString().equals(silentIpv6Host)) {
                    preferIpv4();
                }
            }
            silentIpv6Host = null;
        }

        @Override
        public void callFailed(Call call, IOException e) {
            // IPv4 connected but did not deliver.
            if (usedIpv4 && !call.isCanceled()) {
                stopPreferringIpv4();
            }
        }
    }
}
