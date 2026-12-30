package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Real OkHttp calls over a simulated network: each address has a connect time, and waiting only moves a fake clock. */
public class Ipv6FallbackTest {

    private static final int TIMEOUT_MS = 20_000;
    private static final int WORKER_DEADLINE_MS = 25_000;
    private static final int SILENT = Integer.MAX_VALUE;
    private static final int REFUSED = -1;
    private static final int CANCELLED = -2;
    private static final long FAILED = -1;
    private static final String HOST = "updates.example";

    private final InetAddress v6a = address("2001:db8::a");
    private final InetAddress v6b = address("2001:db8::b");
    private final InetAddress v4a = address("192.0.2.1");
    private final InetAddress v4b = address("192.0.2.2");
    private final Map<InetAddress, Integer> connectMs = new ConcurrentHashMap<>();
    private final Map<String, List<InetAddress>> hosts = new ConcurrentHashMap<>();

    /** Thrown instead of opening a real socket when only the connect order and time matter. */
    private static final class Connected extends RuntimeException {}

    private boolean stopAtConnect;
    private final AtomicInteger posts = new AtomicInteger();
    private MockWebServer server;
    private Network fixed;
    private Network plain;

    /** One client on the simulated network, with or without the fallback. */
    private final class Network {

        final AtomicLong nowMs = new AtomicLong(1_000);
        final List<String> connects = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger checks = new AtomicInteger();
        final Ipv6Fallback fallback;
        OkHttpClient client;

        private final class Pending {

            FutureTask<?> task;
            long delayMs;
            long connectedAt;
        }

        private final ThreadLocal<Pending> scheduled = new ThreadLocal<>();

        Network(boolean withFallback) {
            fallback = new Ipv6Fallback(hosts::get, nowMs::get) {
                @Override
                Future<?> schedule(Runnable task, long delayMs) {
                    Pending pending = new Pending();
                    pending.task = new FutureTask<>(task, null);
                    pending.delayMs = delayMs;
                    scheduled.set(pending);
                    return pending.task;
                }

                @Override
                boolean answers(InetSocketAddress endpoint) {
                    checks.incrementAndGet();
                    int needed = connectMs.get(endpoint.getAddress());
                    boolean ok = needed >= 0 && needed <= CHECK_MS;
                    long done = nowMs.get() + Math.max(0, Math.min(needed, CHECK_MS));
                    // The connect being watched goes on meanwhile, and wins if it finishes first.
                    if (!ok || scheduled.get().connectedAt <= done) return false;
                    nowMs.set(done);
                    return true;
                }

                @Override
                public Socket createSocket() {
                    return new FallbackSocket() {
                        @Override
                        void open(SocketAddress endpoint, int timeout) throws IOException {
                            Pending pending = scheduled.get();
                            simulate(this, endpoint, timeout, pending);
                            super.open(new InetSocketAddress("127.0.0.1", server.getPort()), 5_000);
                        }
                    };
                }
            };
            javax.net.SocketFactory unguarded = new javax.net.SocketFactory() {
                @Override
                public Socket createSocket() {
                    return new Socket() {
                        @Override
                        public void connect(SocketAddress endpoint, int timeout) throws IOException {
                            simulate(this, endpoint, timeout, null);
                            super.connect(new InetSocketAddress("127.0.0.1", server.getPort()), 5_000);
                        }
                    };
                }

                @Override
                public Socket createSocket(String host, int port) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Socket createSocket(String host, int port, InetAddress localHost, int localPort) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Socket createSocket(InetAddress host, int port) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Socket createSocket(InetAddress host, int port, InetAddress localHost, int localPort) {
                    throw new UnsupportedOperationException();
                }
            };
            Dns dns = hosts::get;
            client = new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(withFallback ? fallback : dns)
                .socketFactory(withFallback ? fallback : unguarded)
                .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build();
        }

        private void simulate(Socket socket, SocketAddress endpoint, int timeout, Pending pending) throws IOException {
            InetAddress target = ((InetSocketAddress) endpoint).getAddress();
            assertEquals("every connect keeps the caller's timeout", client.connectTimeoutMillis(), timeout);
            connects.add(target.getHostAddress());
            scheduled.remove();
            int needed = connectMs.get(target);
            if (needed == REFUSED) throw new ConnectException("refused");
            if (needed == CANCELLED) throw new SocketException("Socket closed");
            long start = nowMs.get();
            int wait = Math.min(needed, timeout);
            if (pending != null && !pending.task.isCancelled() && wait > pending.delayMs) {
                nowMs.addAndGet(pending.delayMs);
                pending.connectedAt = needed > timeout ? Long.MAX_VALUE : start + needed;
                scheduled.set(pending);
                pending.task.run();
                scheduled.remove();
                if (socket.isClosed()) throw new SocketException("Socket closed");
            }
            nowMs.set(Math.max(nowMs.get(), start + wait));
            if (needed > timeout) throw new SocketTimeoutException("silent");
            if (stopAtConnect) throw new Connected();
        }

        /** One GET on a new connection; returns the simulated milliseconds spent connecting. */
        long call(String host) throws IOException {
            client.connectionPool().evictAll();
            connects.clear();
            checks.set(0);
            long start = nowMs.get();
            Request request = new Request.Builder().url("http://" + host + "/").build();
            try (Response response = client.newCall(request).execute()) {
                assertEquals(200, response.code());
            } catch (Connected connected) {
                // The simulated connect succeeded.
            }
            return nowMs.get() - start;
        }

        long tryCall(String host) {
            try {
                return call(host);
            } catch (IOException e) {
                return FAILED;
            }
        }

        void close() {
            client.connectionPool().evictAll();
            client.dispatcher().executorService().shutdown();
        }
    }

    private static InetAddress address(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if ("POST".equals(request.getMethod())) {
                        posts.incrementAndGet();
                        return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
                    }
                    return new MockResponse().setBody("ok");
                }
            }
        );
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        fixed = new Network(true);
        plain = new Network(false);
        network(20, 20, 20, 20);
        hosts.put(HOST, Arrays.asList(v6a, v6b, v4a));
    }

    @After
    public void tearDown() throws Exception {
        fixed.close();
        plain.close();
        server.shutdown();
    }

    private void network(int v6aMs, int v6bMs, int v4aMs, int v4bMs) {
        connectMs.put(v6a, v6aMs);
        connectMs.put(v6b, v6bMs);
        connectMs.put(v4a, v4aMs);
        connectMs.put(v4b, v4bMs);
    }

    private void assertConnects(InetAddress... expected) {
        List<String> names = new ArrayList<>();
        for (InetAddress address : expected) names.add(address.getHostAddress());
        assertEquals(names, new ArrayList<>(fixed.connects));
    }

    @Test
    public void healthyDualStackConnectsOnceToTheSameFirstAddress() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertEquals(20, fixed.call(HOST));
            assertConnects(v6a);
            assertEquals(0, fixed.checks.get());
        }
        assertEquals(hosts.get(HOST), fixed.fallback.lookup(HOST));
    }

    @Test
    public void silentIpv6FallsBackQuicklyAndIsRememberedForTenMinutes() throws Exception {
        network(SILENT, SILENT, 20, 20);
        // Head start, one check, a short second IPv6 attempt, IPv4.
        assertEquals(2_000 + 20 + 250 + 20, fixed.call(HOST));
        assertConnects(v6a, v6b, v4a);
        assertEquals(1, fixed.checks.get());

        fixed.nowMs.addAndGet(Ipv6Fallback.PREFER_IPV4_MS - 1_000);
        assertEquals(20, fixed.call(HOST));
        assertConnects(v4a);

        // IPv6 works again: after the note expires, connections start with it as before.
        network(20, 20, 20, 20);
        fixed.nowMs.addAndGet(1_000);
        for (int i = 0; i < 2; i++) {
            assertEquals(20, fixed.call(HOST));
            assertConnects(v6a);
        }
    }

    @Test
    public void slowIpv6IsKept() throws Exception {
        network(1_500, 1_500, 20, 20);
        for (int i = 0; i < 2; i++) {
            assertEquals(1_500, fixed.call(HOST));
            assertConnects(v6a);
        }
    }

    @Test
    public void verySlowIpv6BehavesAsBeforeWhenIpv4IsBroken() throws Exception {
        for (int broken : new int[] { SILENT, REFUSED }) {
            network(5_000, 5_000, broken, broken);
            for (int i = 0; i < 2; i++) {
                assertEquals(5_000, fixed.call(HOST));
                assertConnects(v6a);
            }
        }
    }

    @Test
    public void networkChangeToOneWhereOnlyIpv6WorksIsCheap() throws Exception {
        network(SILENT, SILENT, 20, 20);
        fixed.call(HOST);
        network(20, 20, SILENT, SILENT);
        assertEquals(2_000 + 20 + 20, fixed.call(HOST));
        assertConnects(v4a, v6a);
        assertEquals(20, fixed.call(HOST));
        assertConnects(v6a);
    }

    @Test
    public void networkChangeToSlowIpv6OnlyCostsOneCall() throws Exception {
        network(SILENT, SILENT, 20, 20);
        fixed.call(HOST);
        network(5_000, 5_000, SILENT, SILENT);
        assertEquals(TIMEOUT_MS + 5_000, fixed.call(HOST));
        assertEquals(5_000, fixed.call(HOST));
        assertConnects(v6a);
    }

    @Test
    public void refusedOrCancelledIpv6IsNotRemembered() {
        for (int failure : new int[] { REFUSED, CANCELLED }) {
            network(failure, failure, 20, 20);
            fixed.tryCall(HOST);
            assertEquals(0, fixed.fallback.noteCount());
        }
    }

    @Test
    public void singleStackAndIpv4FirstHostsAreUntouched() throws Exception {
        List<List<InetAddress>> untouched = Arrays.asList(Arrays.asList(v6a, v6b), Arrays.asList(v4a), Arrays.asList(v4a, v6a));
        for (List<InetAddress> addresses : untouched) {
            hosts.put(HOST, addresses);
            assertSame(addresses, fixed.fallback.lookup(HOST));
        }
        // IPv6-only and NAT64/DNS64: a slow route keeps the caller's timeout.
        hosts.put(HOST, Arrays.asList(v6a));
        network(5_000, 5_000, 20, 20);
        assertEquals(5_000, fixed.call(HOST));
        assertEquals(0, fixed.checks.get());
    }

    @Test
    public void postIsSentOnceWhenTheConnectionDropsAfterTheRequest() {
        hosts.put(HOST, Arrays.asList(v6a, v4a));
        network(20, 20, REFUSED, REFUSED);
        for (Network network : Arrays.asList(plain, fixed)) {
            posts.set(0);
            RequestBody body = RequestBody.create("{}", MediaType.parse("application/json"));
            Request request = new Request.Builder()
                .url("http://" + HOST + "/stats")
                .post(body)
                .build();
            try (Response response = network.client.newCall(request).execute()) {
                throw new AssertionError("expected a dropped connection, got " + response.code());
            } catch (IOException expected) {
                assertEquals(1, posts.get());
            }
        }
    }

    @Test
    public void refusedFirstIpv6StillReachesTheSecondAtOnce() throws Exception {
        hosts.put(HOST, Arrays.asList(v6a, v6b, v4a, v4b));
        network(REFUSED, 20, SILENT, SILENT);
        assertEquals(20, fixed.call(HOST));
        assertConnects(v6a, v6b);
    }

    /**
     * Every combination of address states, against OkHttp without the fallback: whatever connected still connects, never
     * more than one check later, and within the background worker's deadline whenever it was before.
     */
    @Test
    public void neverWorseThanPlainOkHttp() {
        stopAtConnect = true;
        int[] states = { 20, 1_500, 3_000, 5_000, REFUSED, SILENT };
        List<List<InetAddress>> orders = Arrays.asList(
            Arrays.asList(v6a, v4a),
            Arrays.asList(v6a, v6b, v4a, v4b),
            Arrays.asList(v6a, v4a, v6b, v4b)
        );
        int host = 0;
        for (List<InetAddress> order : orders) {
            for (int a : states)
                for (int b : order.size() > 2 ? states : new int[] { 20 })
                    for (int c : states) {
                        for (int d : order.size() > 2 ? states : new int[] { 20 }) {
                            network(a, b, c, d);
                            String name = "h" + host++ + ".example";
                            hosts.put(name, order);
                            long before = plain.tryCall(name);
                            // The second call sees any note the first one left.
                            for (int call = 1; call <= 2; call++) {
                                String detail = order + " " + Arrays.asList(a, b, c, d) + " call " + call + ": " + before + " -> ";
                                long after = fixed.tryCall(name);
                                detail += after;
                                assertTrue(detail, fixed.connects.size() <= order.size());
                                assertEquals(detail, before == FAILED, after == FAILED);
                                assertTrue(detail, after <= before + Ipv6Fallback.CHECK_MS);
                                assertTrue(detail, before > WORKER_DEADLINE_MS || after <= WORKER_DEADLINE_MS);
                            }
                        }
                    }
        }
    }

    @Test
    public void bothDeadTakesAsLongAsBefore() {
        network(SILENT, SILENT, SILENT, SILENT);
        for (Network network : Arrays.asList(plain, fixed)) {
            long start = network.nowMs.get();
            assertEquals(FAILED, network.tryCall(HOST));
            assertEquals(3 * TIMEOUT_MS, network.nowMs.get() - start);
        }
    }

    @Test
    public void aLiteralOrAnotherHostDoesNotTouchTheNote() throws Exception {
        InetAddress other = address("2001:db8::c");
        hosts.put("cdn.example", Arrays.asList(other, v4a));
        connectMs.put(other, 20);
        network(SILENT, SILENT, 20, REFUSED);
        fixed.call(HOST);

        // OkHttp 4.12 does not look literals up, so these run right after HOST's lookup on this thread.
        for (InetAddress literal : Arrays.asList(v4a, v4b)) {
            hosts.put(literal.getHostAddress(), Arrays.asList(address(literal.getHostAddress())));
        }
        assertEquals(FAILED, fixed.tryCall(v4b.getHostAddress()));
        connectMs.put(v4a, REFUSED);
        fixed.fallback.lookup(HOST);
        assertEquals(FAILED, fixed.tryCall(v4a.getHostAddress()));
        connectMs.put(v4a, 20);

        fixed.call("cdn.example");
        assertConnects(other);
        assertEquals(20, fixed.call(HOST));
        assertConnects(v4a);
    }

    @Test
    public void notesAreBoundedAndExpiredOnesDropped() throws Exception {
        network(SILENT, SILENT, 20, 20);
        for (int i = 0; i < 100; i++) {
            hosts.put("h" + i + ".example", Arrays.asList(v6a, v4a));
            fixed.call("h" + i + ".example");
            assertTrue(fixed.fallback.noteCount() <= Ipv6Fallback.MAX_NOTES);
        }
        // The newest are kept.
        assertEquals(20, fixed.call("h99.example"));
        fixed.nowMs.addAndGet(Ipv6Fallback.PREFER_IPV4_MS);
        fixed.call("h0.example");
        assertEquals(1, fixed.fallback.noteCount());
    }

    @Test
    public void concurrentCallsAllSucceed() throws Exception {
        network(SILENT, SILENT, 20, 20);
        ExecutorService threads = Executors.newFixedThreadPool(8);
        try {
            List<Future<Integer>> codes = new ArrayList<>();
            for (int i = 0; i < 80; i++) {
                Request request = new Request.Builder()
                    .url("http://" + HOST + "/" + i)
                    .header("Connection", "close")
                    .build();
                codes.add(
                    threads.submit(() -> {
                        try (Response response = fixed.client.newCall(request).execute()) {
                            return response.code();
                        }
                    })
                );
            }
            for (Future<Integer> code : codes) {
                assertEquals(200, (int) code.get(30, TimeUnit.SECONDS));
            }
        } finally {
            threads.shutdownNow();
        }
        assertTrue(Collections.frequency(fixed.connects, v6a.getHostAddress()) <= 8);
    }

    /** The real timer and thread: the check closes a blocked connect, and a connect that ended first is left alone. */
    @Test
    public void theTimerAbandonsOnlyAConnectThatIsStillWaiting() throws Exception {
        AtomicInteger blockMs = new AtomicInteger(10_000);
        Ipv6Fallback real = new Ipv6Fallback(hosts::get, System::nanoTime) {
            @Override
            Future<?> schedule(Runnable task, long delayMs) {
                return super.schedule(task, 20);
            }

            @Override
            boolean answers(InetSocketAddress endpoint) {
                return true;
            }

            @Override
            public Socket createSocket() {
                return new FallbackSocket() {
                    @Override
                    void open(SocketAddress endpoint, int timeout) throws IOException {
                        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(blockMs.get());
                        while (System.nanoTime() < end) {
                            if (isClosed()) throw new SocketException("Socket closed");
                            Thread.onSpinWait();
                        }
                    }
                };
            }
        };
        InetSocketAddress endpoint = new InetSocketAddress(v6a, 443);
        real.lookup(HOST);
        Exception failure = null;
        try {
            real.createSocket().connect(endpoint, TIMEOUT_MS);
        } catch (SocketTimeoutException e) {
            failure = e;
        }
        assertEquals("Connect timed out", failure.getMessage());
        assertEquals(1, real.noteCount());

        // Connects ending around the moment the check runs: either a usable socket or a timeout, never a closed socket.
        blockMs.set(20);
        for (int i = 0; i < 50; i++) {
            hosts.put("r" + i, Arrays.asList(v6a, v4a));
            real.lookup("r" + i);
            Socket socket = real.createSocket();
            boolean connected = true;
            try {
                socket.connect(endpoint, TIMEOUT_MS);
            } catch (SocketTimeoutException e) {
                connected = false;
            }
            Thread.sleep(2);
            if (connected) assertTrue("closed after connecting", !socket.isClosed());
        }
    }

    @Test
    public void everyUpdaterClientUsesTheFallbackUnlessOkHttpRacesAddresses() {
        OkHttpClient shared = DownloadService.sharedClient;
        assertEquals(!Ipv6Fallback.okHttpRacesAddresses(), shared.dns() instanceof Ipv6Fallback);
        assertEquals(!Ipv6Fallback.okHttpRacesAddresses(), shared.socketFactory() instanceof Ipv6Fallback);
        OkHttpClient derived = shared.newBuilder().connectTimeout(60, TimeUnit.SECONDS).build();
        assertSame(shared.dns(), derived.dns());
        assertSame(shared.socketFactory(), derived.socketFactory());
    }
}
