package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Real OkHttp calls over a simulated network: each address has a connect time, and waiting only moves a fake clock. */
public class Ipv6FallbackTest {

    private static final int TIMEOUT_MS = 20_000;
    private static final int SILENT = Integer.MAX_VALUE;
    private static final int REFUSED = -1;
    private static final int CANCELLED = -2;
    private static final String HOST = "updates.example";

    private final InetAddress v6a = address("2001:db8::a");
    private final InetAddress v6b = address("2001:db8::b");
    private final InetAddress v4 = address("192.0.2.1");
    private final AtomicLong nowMs = new AtomicLong(1_000);
    private final Map<InetAddress, Integer> connectMs = new HashMap<>();
    private final Map<String, List<InetAddress>> hosts = new HashMap<>();
    private final List<String> connects = Collections.synchronizedList(new ArrayList<>());
    private MockWebServer server;
    private OkHttpClient client;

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
                    return new MockResponse().setBody("ok");
                }
            }
        );
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        Ipv6Fallback fallback = new Ipv6Fallback((host) -> hosts.get(host), nowMs::get) {
            @Override
            public Socket createSocket() {
                return new FallbackSocket() {
                    @Override
                    void open(SocketAddress endpoint, int timeout) throws IOException {
                        InetAddress target = ((InetSocketAddress) endpoint).getAddress();
                        connects.add(target.getHostAddress() + "/" + timeout);
                        int needed = connectMs.get(target);
                        if (needed == REFUSED) throw new ConnectException("refused");
                        if (needed == CANCELLED) throw new SocketException("Socket closed");
                        nowMs.addAndGet(Math.min(needed, timeout));
                        if (needed > timeout) throw new SocketTimeoutException("silent");
                        super.open(new InetSocketAddress("127.0.0.1", server.getPort()), 5_000);
                    }
                };
            }
        };
        client = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(fallback)
            .socketFactory(fallback)
            .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build();
        hosts.put(HOST, Arrays.asList(v6a, v6b, v4));
        network(20, 20, 20);
    }

    @After
    public void tearDown() throws Exception {
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdown();
        server.shutdown();
    }

    private void network(int v6aMs, int v6bMs, int v4Ms) {
        connectMs.put(v6a, v6aMs);
        connectMs.put(v6b, v6bMs);
        connectMs.put(v4, v4Ms);
    }

    /** One request on a new connection; returns the simulated milliseconds spent connecting. */
    private long call(String host) throws IOException {
        client.connectionPool().evictAll();
        connects.clear();
        long start = nowMs.get();
        Request request = new Request.Builder().url("http://" + host + "/").build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        return nowMs.get() - start;
    }

    private static String full(InetAddress address) {
        return address.getHostAddress() + "/" + TIMEOUT_MS;
    }

    private static String shortTry(InetAddress address) {
        return address.getHostAddress() + "/" + Ipv6Fallback.FIRST_IPV6_CONNECT_MS;
    }

    @Test
    public void healthyDualStackConnectsOnceToTheSameFirstAddress() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertEquals(20, call(HOST));
            assertEquals(Arrays.asList(shortTry(v6a)), connects);
        }
    }

    @Test
    public void silentIpv6FallsBackQuicklyAndIsRememberedForTenMinutes() throws Exception {
        network(SILENT, SILENT, 20);
        assertEquals(2_020, call(HOST));
        assertEquals(Arrays.asList(shortTry(v6a), full(v4)), connects);

        nowMs.addAndGet(Ipv6Fallback.PREFER_IPV4_MS - 1_000);
        assertEquals(20, call(HOST));
        assertEquals(Arrays.asList(full(v4)), connects);

        // IPv6 works again: after the note expires, connections start with it as before.
        network(20, 20, 20);
        nowMs.addAndGet(1_000);
        assertEquals(20, call(HOST));
        assertEquals(Arrays.asList(shortTry(v6a)), connects);
        assertEquals(20, call(HOST));
        assertEquals(Arrays.asList(shortTry(v6a)), connects);
    }

    @Test
    public void slowIpv6IsKept() throws Exception {
        network(1_500, 1_500, 20);
        for (int i = 0; i < 2; i++) {
            assertEquals(1_500, call(HOST));
            assertEquals(Arrays.asList(shortTry(v6a)), connects);
        }
    }

    @Test
    public void ipv6SlowerThanTheShortTryStillConnectsWhenIpv4IsBroken() throws Exception {
        for (int broken : new int[] { SILENT, REFUSED }) {
            network(5_000, 5_000, broken);
            call(HOST);
            assertEquals(Arrays.asList(shortTry(v6a), full(v4), full(v6a)), connects);
        }
    }

    @Test
    public void brokenIpv4KeepsUsingIpv6() throws Exception {
        network(20, 20, SILENT);
        assertEquals(20, call(HOST));
        assertEquals(20, call(HOST));
        assertEquals(Arrays.asList(shortTry(v6a)), connects);
    }

    @Test
    public void failedIpv4ClearsTheNoteAfterANetworkChange() throws Exception {
        network(SILENT, SILENT, 20);
        call(HOST);
        // New network: IPv6 works, IPv4 does not.
        network(20, 20, SILENT);
        assertEquals(TIMEOUT_MS + 20, call(HOST));
        assertEquals(Arrays.asList(full(v4), full(v6a)), connects);
        assertEquals(20, call(HOST));
        assertEquals(Arrays.asList(shortTry(v6a)), connects);
    }

    @Test
    public void refusedOrCancelledIpv6IsNotRemembered() throws Exception {
        for (int failure : new int[] { REFUSED, CANCELLED }) {
            network(failure, failure, 20);
            call(HOST);
            network(20, 20, 20);
            call(HOST);
            assertEquals(Arrays.asList(shortTry(v6a)), connects);
        }
    }

    @Test
    public void bothDeadTriesEveryAddressWithTheFullTimeout() {
        network(SILENT, SILENT, SILENT);
        long start = nowMs.get();
        assertThrows(IOException.class, () -> call(HOST));
        assertEquals(Arrays.asList(shortTry(v6a), full(v4), full(v6a), full(v6b)), connects);
        // Without the fallback this is 3 full timeouts.
        assertEquals(3 * TIMEOUT_MS + Ipv6Fallback.FIRST_IPV6_CONNECT_MS, nowMs.get() - start);
    }

    @Test
    public void singleStackAndIpv4FirstHostsAreUntouched() throws Exception {
        List<List<InetAddress>> untouched = Arrays.asList(Arrays.asList(v6a, v6b), Arrays.asList(v4), Arrays.asList(v4, v6a));
        Ipv6Fallback fallback = (Ipv6Fallback) client.dns();
        for (List<InetAddress> addresses : untouched) {
            hosts.put(HOST, addresses);
            assertSame(addresses, fallback.lookup(HOST));
        }
        // IPv6-only and NAT64/DNS64: a slow route keeps the caller's timeout.
        hosts.put(HOST, Arrays.asList(v6a));
        network(5_000, 5_000, 20);
        assertEquals(5_000, call(HOST));
        assertEquals(Arrays.asList(full(v6a)), connects);
    }

    @Test
    public void aBrokenHostDoesNotReorderAnotherHost() throws Exception {
        InetAddress other = address("2001:db8::c");
        hosts.put("cdn.example", Arrays.asList(other, v4));
        connectMs.put(other, 20);
        network(SILENT, SILENT, 20);
        call(HOST);
        call("cdn.example");
        assertEquals(Arrays.asList(shortTry(other)), connects);
    }

    @Test
    public void aCallerTimeoutBelowTheShortTryIsKept() throws Exception {
        client = client.newBuilder().connectTimeout(1_000, TimeUnit.MILLISECONDS).build();
        network(SILENT, SILENT, 20);
        assertEquals(1_020, call(HOST));
        assertEquals(20, call(HOST));
    }

    @Test
    public void concurrentCallsEachMakeOneShortTry() throws Exception {
        network(SILENT, SILENT, 20);
        ExecutorService threads = Executors.newFixedThreadPool(8);
        try {
            List<Future<Integer>> codes = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                Request request = new Request.Builder()
                    .url("http://" + HOST + "/" + i)
                    .header("Connection", "close")
                    .build();
                codes.add(
                    threads.submit(() -> {
                        try (Response response = client.newCall(request).execute()) {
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
        for (String connect : new ArrayList<>(connects)) {
            assertTrue(connect, connect.equals(shortTry(v6a)) || connect.equals(full(v4)));
        }
        assertTrue(Collections.frequency(connects, shortTry(v6a)) <= 8);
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
