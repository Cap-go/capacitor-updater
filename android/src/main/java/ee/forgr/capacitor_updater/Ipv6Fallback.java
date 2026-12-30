package ee.forgr.capacitor_updater;

import android.os.SystemClock;
import java.io.IOException;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import javax.net.SocketFactory;
import okhttp3.Dns;
import okhttp3.OkHttpClient;

/**
 * OkHttp 4 connects to one address at a time and forgets connect timeouts, so on a network with a broken IPv6 route
 * every new connection waits one full connect timeout per IPv6 address before it tries IPv4.
 *
 * <p>When an IPv6 connect is silent for {@link #HEAD_START_MS} and the host also has IPv4, this checks that IPv4
 * answers. Only then is the IPv6 attempt abandoned, so OkHttp moves on, and the host lists IPv4 first for
 * {@link #PREFER_IPV4_MS}. Otherwise the attempt keeps the caller's full timeout, as without this class. Addresses are
 * never added, repeated or dropped: OkHttp may replay a request once per remaining address.
 */
class Ipv6Fallback extends SocketFactory implements Dns {

    // Long enough for a slow link and one lost SYN (retransmitted after 1 s).
    static final int HEAD_START_MS = 2_000;
    // The other addresses of a family that was just abandoned.
    static final int NEXT_HEAD_START_MS = 250;
    static final int CHECK_MS = 2_000;
    static final long PREFER_IPV4_MS = 10 * 60_000L;
    static final int MAX_NOTES = 16;

    /** The dual-stack host this thread resolved last. OkHttp 4 resolves and connects on the call's own thread. */
    private static final class Lookup {

        final String host;
        final List<InetAddress> addresses;
        // Family abandoned during this call.
        volatile Class<?> abandoned;

        Lookup(String host, List<InetAddress> addresses) {
            this.host = host;
            this.addresses = addresses;
        }

        /** By identity, so a literal or a proxy with the same IP is not mistaken for this host. */
        int indexOf(InetAddress address) {
            for (int i = 0; i < addresses.size(); i++) {
                if (addresses.get(i) == address) {
                    return i;
                }
            }
            return -1;
        }

        /** The next address of the other family, or null. */
        InetAddress alternative(int index) {
            Class<?> family = addresses.get(index).getClass();
            for (int i = index + 1; i < addresses.size(); i++) {
                if (addresses.get(i).getClass() != family) {
                    return addresses.get(i);
                }
            }
            return null;
        }
    }

    private final Dns dns;
    private final LongSupplier clockMs;
    private final ScheduledThreadPoolExecutor timer;
    private final ThreadLocal<Lookup> lookups = new ThreadLocal<>();
    // Host to the time its IPv6 was abandoned, oldest first.
    private final Map<String, Long> notes = new LinkedHashMap<>();

    Ipv6Fallback(Dns dns, LongSupplier clockMs) {
        this.dns = dns;
        this.clockMs = clockMs;
        timer = new ScheduledThreadPoolExecutor(1, (task) -> {
            Thread thread = new Thread(task, "capgo-ipv6-fallback");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        timer.setKeepAliveTime(10, TimeUnit.SECONDS);
        timer.allowCoreThreadTimeOut(true);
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
        List<InetAddress> addresses = dns.lookup(host);
        if (addresses.isEmpty() || !(addresses.get(0) instanceof Inet6Address)) {
            return addresses;
        }
        List<InetAddress> ipv4First = new ArrayList<>();
        for (InetAddress address : addresses) {
            if (address instanceof Inet4Address) ipv4First.add(address);
        }
        if (ipv4First.isEmpty()) {
            return addresses;
        }
        if (isNoted(host)) {
            for (InetAddress address : addresses) {
                if (address instanceof Inet6Address) ipv4First.add(address);
            }
            addresses = ipv4First;
        }
        lookups.set(new Lookup(host, addresses));
        return addresses;
    }

    private boolean isNoted(String host) {
        synchronized (notes) {
            Long at = notes.get(host);
            return at != null && clockMs.getAsLong() - at < PREFER_IPV4_MS;
        }
    }

    private void note(String host) {
        synchronized (notes) {
            long now = clockMs.getAsLong();
            notes.values().removeIf((at) -> now - at >= PREFER_IPV4_MS);
            notes.remove(host);
            if (notes.size() >= MAX_NOTES) {
                notes.remove(notes.keySet().iterator().next());
            }
            notes.put(host, now);
        }
    }

    private void forget(String host) {
        synchronized (notes) {
            notes.remove(host);
        }
    }

    int noteCount() {
        synchronized (notes) {
            return notes.size();
        }
    }

    /** Runs the task later unless cancelled. */
    Future<?> schedule(Runnable task, long delayMs) {
        return timer.schedule(task, delayMs, TimeUnit.MILLISECONDS);
    }

    /** Whether the address accepts a TCP connection. */
    boolean answers(InetSocketAddress endpoint) {
        try (Socket socket = new Socket()) {
            socket.connect(endpoint, CHECK_MS);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public Socket createSocket() {
        return new FallbackSocket();
    }

    class FallbackSocket extends Socket {

        // Set once, by whichever comes first: the end of the connect or its abandonment.
        private final AtomicBoolean settled = new AtomicBoolean();

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            Lookup lookup = lookups.get();
            InetAddress address = endpoint instanceof InetSocketAddress ? ((InetSocketAddress) endpoint).getAddress() : null;
            int index = lookup == null ? -1 : lookup.indexOf(address);
            if (index < 0) {
                lookups.remove();
                open(endpoint, timeout);
                return;
            }
            InetAddress alternative = lookup.alternative(index);
            Future<?> check = null;
            if (alternative != null) {
                InetSocketAddress other = new InetSocketAddress(alternative, ((InetSocketAddress) endpoint).getPort());
                int headStart = lookup.abandoned == address.getClass() ? NEXT_HEAD_START_MS : HEAD_START_MS;
                check = schedule(() -> abandonIfAnswers(lookup, address, other), headStart);
            }
            try {
                open(endpoint, timeout);
                if (!settled.compareAndSet(false, true)) {
                    throw new SocketTimeoutException("Abandoned for the other address family");
                }
            } catch (IOException e) {
                if (!settled.compareAndSet(false, true)) {
                    // Closed by the check: report the silent address as OkHttp expects, so it tries the next one.
                    SocketTimeoutException silent = new SocketTimeoutException("Connect timed out");
                    silent.initCause(e);
                    throw silent;
                }
                // A cancelled call is a plain SocketException and says nothing about the route.
                boolean routeFailed =
                    e instanceof SocketTimeoutException || e instanceof ConnectException || e instanceof NoRouteToHostException;
                if (routeFailed && address instanceof Inet4Address) {
                    forget(lookup.host);
                }
                throw e;
            } finally {
                if (check != null) {
                    check.cancel(false);
                }
            }
            lookups.remove();
        }

        private void abandonIfAnswers(Lookup lookup, InetAddress address, InetSocketAddress other) {
            if (settled.get()) {
                return;
            }
            boolean ipv6 = address instanceof Inet6Address;
            // A note made since this lookup means another connection just saw IPv4 answer.
            boolean known = lookup.abandoned == address.getClass() || (ipv6 && isNoted(lookup.host));
            if ((!known && !answers(other)) || !settled.compareAndSet(false, true)) {
                return;
            }
            lookup.abandoned = address.getClass();
            if (ipv6) {
                note(lookup.host);
            } else {
                forget(lookup.host);
            }
            try {
                close();
            } catch (IOException ignored) {
                // The connect ends on its own timeout.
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
