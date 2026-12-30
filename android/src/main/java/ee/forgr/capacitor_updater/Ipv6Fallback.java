package ee.forgr.capacitor_updater;

import android.os.SystemClock;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import javax.net.SocketFactory;
import okhttp3.Dns;
import okhttp3.OkHttpClient;

/**
 * OkHttp 4 connects to one address at a time and forgets connect timeouts, so on a network with a broken IPv6 route
 * every new connection waits one full connect timeout per IPv6 address before it tries IPv4.
 *
 * <p>For hosts whose first address is IPv6 and that also have IPv4: the first IPv6 attempt gets {@link #FIRST_IPV6_CONNECT_MS},
 * then IPv4, then every IPv6 address again with the caller's full timeout, so a slow IPv6 route that is the only
 * working one still connects. After such a timeout the host tries IPv4 first for {@link #PREFER_IPV4_MS}, or until an
 * IPv4 connect fails. Other hosts, and connections whose first attempt works, behave exactly as before.
 */
class Ipv6Fallback extends SocketFactory implements Dns {

    // Long enough for a slow link and one lost SYN (retransmitted after 1 s).
    static final int FIRST_IPV6_CONNECT_MS = 2_000;
    static final long PREFER_IPV4_MS = 10 * 60_000L;

    /** The dual-stack host this thread resolved last. OkHttp 4 resolves and connects on the call's own thread. */
    private static final class Lookup {

        final String host;
        // Matched by identity and used once: the same address comes back later in the list with the full timeout.
        InetAddress firstIpv6;

        Lookup(String host, InetAddress firstIpv6) {
            this.host = host;
            this.firstIpv6 = firstIpv6;
        }
    }

    private final Dns dns;
    private final LongSupplier clockMs;
    private final ThreadLocal<Lookup> lookups = new ThreadLocal<>();
    private final Map<String, Long> ipv6TimedOutAt = new ConcurrentHashMap<>();

    Ipv6Fallback(Dns dns, LongSupplier clockMs) {
        this.dns = dns;
        this.clockMs = clockMs;
    }

    static OkHttpClient.Builder install(OkHttpClient.Builder builder) {
        if (okHttpRacesAddresses()) {
            return builder;
        }
        // elapsedRealtime keeps counting in deep sleep, unlike nanoTime.
        Ipv6Fallback fallback = new Ipv6Fallback(Dns.SYSTEM, SystemClock::elapsedRealtime);
        return builder.dns(fallback).socketFactory(fallback);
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
        lookups.remove();
        List<InetAddress> all = dns.lookup(host);
        if (all.isEmpty() || !(all.get(0) instanceof Inet6Address)) {
            return all;
        }
        List<InetAddress> ipv4 = new ArrayList<>();
        List<InetAddress> ipv6 = new ArrayList<>();
        for (InetAddress address : all) {
            (address instanceof Inet6Address ? ipv6 : ipv4).add(address);
        }
        if (ipv4.isEmpty()) {
            return all;
        }
        List<InetAddress> ordered = new ArrayList<>();
        InetAddress firstIpv6 = null;
        if (!prefersIpv4(host)) {
            firstIpv6 = ipv6.get(0);
            ordered.add(firstIpv6);
        }
        ordered.addAll(ipv4);
        ordered.addAll(ipv6);
        lookups.set(new Lookup(host, firstIpv6));
        return ordered;
    }

    private boolean prefersIpv4(String host) {
        Long at = ipv6TimedOutAt.get(host);
        if (at == null) {
            return false;
        }
        if (clockMs.getAsLong() - at < PREFER_IPV4_MS) {
            return true;
        }
        ipv6TimedOutAt.remove(host, at);
        return false;
    }

    @Override
    public Socket createSocket() {
        return new FallbackSocket();
    }

    class FallbackSocket extends Socket {

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            Lookup lookup = lookups.get();
            InetAddress address = endpoint instanceof InetSocketAddress ? ((InetSocketAddress) endpoint).getAddress() : null;
            if (lookup == null || address == null) {
                open(endpoint, timeout);
            } else if (address == lookup.firstIpv6) {
                lookup.firstIpv6 = null;
                try {
                    // 0 means no timeout.
                    open(endpoint, timeout > 0 ? Math.min(timeout, FIRST_IPV6_CONNECT_MS) : FIRST_IPV6_CONNECT_MS);
                } catch (SocketTimeoutException e) {
                    // Only a silent route is noted: a refusal is fast, and a cancelled call is not a timeout.
                    ipv6TimedOutAt.put(lookup.host, clockMs.getAsLong());
                    throw e;
                }
            } else {
                try {
                    open(endpoint, timeout);
                } catch (IOException e) {
                    if (address instanceof Inet4Address) {
                        // IPv4 is no better (or the network changed): the next connection starts with IPv6 again.
                        ipv6TimedOutAt.remove(lookup.host);
                    }
                    throw e;
                }
            }
        }

        /** The plain connect. Tests replace it with a simulated network. */
        void open(SocketAddress endpoint, int timeout) throws IOException {
            super.connect(endpoint, timeout);
        }
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return SocketFactory.getDefault().createSocket(host, port);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return SocketFactory.getDefault().createSocket(host, port, localHost, localPort);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return SocketFactory.getDefault().createSocket(host, port);
    }

    @Override
    public Socket createSocket(InetAddress host, int port, InetAddress localHost, int localPort) throws IOException {
        return SocketFactory.getDefault().createSocket(host, port, localHost, localPort);
    }
}
