package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.SocketFactory;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.Dns;
import okhttp3.EventListener;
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
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Real OkHttp calls over a simulated network: each address has a connect time, and waiting only moves a fake clock. */
public class Ipv6FallbackTest {

    private static final int TIMEOUT_MS = 20_000;
    private static final int WORKER_DEADLINE_MS = 25_000;
    private static final int SILENT = Integer.MAX_VALUE;
    private static final int REFUSED = -1;
    private static final int CANCELLED = -2;
    private static final long FAILED = -1;
    private static final String HOST = "updates.example";
    private static final String CDN = "cdn.example";

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final InetAddress v6a = address(HOST, "2001:db8::a");
    private final InetAddress v6b = address(HOST, "2001:db8::b");
    private final InetAddress v4a = address(HOST, "192.0.2.1");
    private final InetAddress v4b = address(HOST, "192.0.2.2");
    private final InetAddress cdn6 = address(CDN, "2001:db8::c");
    private final InetAddress cdn4 = address(CDN, "192.0.2.3");
    private final Map<String, Integer> connectMs = new ConcurrentHashMap<>();
    private final Map<String, Integer> serverPorts = new ConcurrentHashMap<>();
    private final Map<String, List<InetAddress>> hosts = new ConcurrentHashMap<>();

    /** Thrown instead of opening a real socket when only the connect order and time matter. */
    private static final class Connected extends RuntimeException {}

    private boolean stopAtConnect;
    private final AtomicInteger posts = new AtomicInteger();
    private final List<MockWebServer> servers = new ArrayList<>();
    private MockWebServer server;
    private Network fixed;
    private Network plain;

    /** One client on the simulated network, with or without the fallback. */
    private final class Network extends SocketFactory {

        final AtomicLong nowMs = new AtomicLong(1_000_000_000_000L);
        final List<String> connects = Collections.synchronizedList(new ArrayList<>());
        final Ipv6Fallback fallback;
        OkHttpClient client;

        Network(boolean withFallback) {
            Dns dns = hosts::get;
            fallback = new Ipv6Fallback(dns, nowMs::get);
            OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(dns)
                .socketFactory(this)
                .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            client = (withFallback ? builder.dns(fallback).eventListenerFactory(fallback) : builder).build();
        }

        @Override
        public Socket createSocket() {
            return new Socket() {
                @Override
                public void connect(SocketAddress endpoint, int timeout) throws IOException {
                    int port = simulate((InetSocketAddress) endpoint, timeout);
                    super.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
                }
            };
        }

        private int simulate(InetSocketAddress endpoint, int timeout) throws IOException {
            assertEquals("every connect keeps the caller's timeout", client.connectTimeoutMillis(), timeout);
            String target = endpoint.getAddress().getHostAddress();
            connects.add(target);
            // A state set for one port wins over the address's.
            Integer onPort = connectMs.get(target + "/" + endpoint.getPort());
            int needed = onPort != null ? onPort : connectMs.get(target);
            if (needed == REFUSED) throw new ConnectException("refused");
            if (needed == CANCELLED) throw new SocketException("Socket closed");
            nowMs.addAndGet(Math.min(needed, timeout));
            if (needed > timeout) throw new SocketTimeoutException("silent");
            if (stopAtConnect) throw new Connected();
            return serverPorts.getOrDefault(target, server.getPort());
        }

        /** One GET on a new connection; returns the simulated milliseconds spent connecting. */
        long get(String url) throws IOException {
            client.connectionPool().evictAll();
            connects.clear();
            long start = nowMs.get();
            try (Response response = client.newCall(new Request.Builder().url(url).build()).execute()) {
                assertEquals(200, response.code());
                response.body().string();
            } catch (Connected connected) {
                // The simulated connect succeeded.
            }
            return nowMs.get() - start;
        }

        long call(String host) throws IOException {
            return get("http://" + host + "/");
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
    }

    private static InetAddress address(String host, String literal) {
        try {
            return InetAddress.getByAddress(host, InetAddress.getByName(literal).getAddress());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private MockWebServer startServer(SSLContext tls) throws IOException {
        MockWebServer started = new MockWebServer();
        started.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if ("POST".equals(request.getMethod())) {
                        posts.incrementAndGet();
                        return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
                    }
                    if ("/stall".equals(request.getPath())) {
                        return new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
                    }
                    return new MockResponse().setBody("ok");
                }
            }
        );
        if (tls != null) started.useHttps(tls.getSocketFactory(), false);
        started.start(InetAddress.getByName("127.0.0.1"), 0);
        servers.add(started);
        return started;
    }

    @Before
    public void setUp() throws Exception {
        server = startServer(null);
        fixed = new Network(true);
        plain = new Network(false);
        network(20, 20, 20, 20);
        state(cdn6, 20);
        state(cdn4, 20);
        hosts.put(HOST, Arrays.asList(v6a, v6b, v4a));
        hosts.put(CDN, Arrays.asList(cdn6, cdn4));
    }

    @After
    public void tearDown() throws Exception {
        fixed.close();
        plain.close();
        for (MockWebServer started : servers) started.shutdown();
    }

    private void state(InetAddress address, int ms) {
        connectMs.put(address.getHostAddress(), ms);
    }

    private void network(int v6aMs, int v6bMs, int v4aMs, int v4bMs) {
        state(v6a, v6aMs);
        state(v6b, v6bMs);
        state(v4a, v4aMs);
        state(v4b, v4bMs);
    }

    /** Leaves the client preferring IPv4, as after one call on a network with broken IPv6. */
    private void learnBrokenIpv6(Network network) throws IOException {
        InetAddress dead = address("learn.example", "2001:db8::dead");
        InetAddress good = address("learn.example", "192.0.2.99");
        hosts.put("learn.example", Arrays.asList(dead, good));
        state(dead, SILENT);
        state(good, 20);
        boolean stop = stopAtConnect;
        stopAtConnect = false;
        network.call("learn.example");
        stopAtConnect = stop;
        assertTrue(network.fallback.prefersIpv4());
    }

    private void assertConnects(InetAddress... expected) {
        List<String> names = new ArrayList<>();
        for (InetAddress address : expected) names.add(address.getHostAddress());
        assertEquals(names, new ArrayList<>(fixed.connects));
    }

    @Test
    public void healthyDualStackIsUntouched() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertEquals(20, fixed.call(HOST));
            assertConnects(v6a);
        }
        assertSame(hosts.get(HOST), fixed.fallback.lookup(HOST));
    }

    @Test
    public void onlyTheFirstCallWaitsForABrokenIpv6AndEveryHostSkipsItForTenMinutes() throws Exception {
        network(SILENT, SILENT, 20, 20);
        state(cdn6, SILENT);
        assertEquals(2 * TIMEOUT_MS + 20, fixed.call(HOST));
        assertConnects(v6a, v6b, v4a);

        assertEquals(20, fixed.call(HOST));
        assertConnects(v4a);
        assertEquals(20, fixed.call(CDN));
        assertConnects(cdn4);

        fixed.nowMs.addAndGet(Ipv6Fallback.REMEMBER_MS - 1_000);
        assertEquals(20, fixed.call(HOST));

        // Using IPv4 does not extend it, and a repaired IPv6 is used again.
        fixed.nowMs.addAndGet(1_000);
        network(20, 20, 20, 20);
        assertEquals(20, fixed.call(HOST));
        assertConnects(v6a);
    }

    @Test
    public void aClockSetBackDropsThePreference() throws Exception {
        learnBrokenIpv6(fixed);
        fixed.nowMs.addAndGet(-60 * 60_000L);
        assertFalse(fixed.fallback.prefersIpv4());
    }

    @Test
    public void onlyOneIpv4AddressMovesAndNoneIsAddedOrDropped() throws Exception {
        learnBrokenIpv6(fixed);
        hosts.put(HOST, Arrays.asList(v6a, v6b, v4a, v4b));
        assertEquals(Arrays.asList(v4a, v6a, v6b, v4b), fixed.fallback.lookup(HOST));
        hosts.put(HOST, Arrays.asList(v6a, v4a, v6b, v4b));
        assertEquals(Arrays.asList(v4a, v6a, v6b, v4b), fixed.fallback.lookup(HOST));
        assertEquals("the DNS result is not modified", v6a, hosts.get(HOST).get(0));
        for (List<InetAddress> untouched : Arrays.asList(Arrays.asList(v6a, v6b), Arrays.asList(v4a), Arrays.asList(v4a, v6a))) {
            hosts.put(HOST, untouched);
            assertSame(untouched, fixed.fallback.lookup(HOST));
        }
    }

    @Test
    public void slowRefusedOrCancelledIpv6TeachesNothing() {
        for (int state : new int[] { 1_500, 5_000, 19_000, REFUSED, CANCELLED }) {
            network(state, state, 20, 20);
            fixed.tryCall(HOST);
            assertFalse(fixed.fallback.prefersIpv4());
        }
    }

    @Test
    public void ipv6ThatWorksOnAnotherAddressTeachesNothing() throws Exception {
        network(SILENT, 20, 20, 20);
        fixed.call(HOST);
        assertConnects(v6a, v6b);
        assertFalse(fixed.fallback.prefersIpv4());
    }

    @Test
    public void slowIpv4TeachesNothing() throws Exception {
        network(SILENT, SILENT, Ipv6Fallback.QUICK_MS + 1, 20);
        fixed.call(HOST);
        assertFalse(fixed.fallback.prefersIpv4());
    }

    @Test
    public void aSlowTlsHandshakeStillCounts() {
        EventListener listener = fixed.fallback.create(null);
        InetSocketAddress silent = new InetSocketAddress(v6a, 443);
        InetSocketAddress good = new InetSocketAddress(v4a, 443);
        listener.connectStart(null, silent, Proxy.NO_PROXY);
        listener.connectFailed(null, silent, Proxy.NO_PROXY, null, new SocketTimeoutException());
        listener.connectStart(null, good, Proxy.NO_PROXY);
        fixed.nowMs.addAndGet(20);
        listener.secureConnectStart(null);
        fixed.nowMs.addAndGet(5_000);
        assertFalse(fixed.fallback.prefersIpv4());
        listener.connectEnd(null, good, Proxy.NO_PROXY, null);
        assertTrue(fixed.fallback.prefersIpv4());
    }

    @Test
    public void aRedirectToAnotherHostTeachesNothing() throws Exception {
        // HOST is served over IPv6 after one silent address, then sends the call to an IPv4-only host.
        MockWebServer redirecting = new MockWebServer();
        servers.add(redirecting);
        redirecting.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "http://" + CDN + "/"));
        redirecting.start(InetAddress.getByName("127.0.0.1"), 0);
        serverPorts.put(v6b.getHostAddress(), redirecting.getPort());
        network(SILENT, 20, 20, 20);
        hosts.put(CDN, Arrays.asList(cdn4));
        fixed.call(HOST);
        assertConnects(v6a, v6b, cdn4);
        assertFalse(fixed.fallback.prefersIpv4());

        // The same, sent to another port of HOST that only IPv4 serves.
        redirecting.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "http://" + HOST + ":8002/"));
        connectMs.put(v6a.getHostAddress() + "/8002", REFUSED);
        connectMs.put(v6b.getHostAddress() + "/8002", REFUSED);
        fixed.call(HOST);
        assertConnects(v6a, v6b, v6a, v6b, v4a);
        assertFalse(fixed.fallback.prefersIpv4());

        // A silent IPv6 of one host and a working IPv4 of another.
        EventListener listener = fixed.fallback.create(null);
        InetSocketAddress silent = new InetSocketAddress(v6a, 443);
        InetSocketAddress other = new InetSocketAddress(cdn4, 443);
        listener.connectStart(null, silent, Proxy.NO_PROXY);
        listener.connectFailed(null, silent, Proxy.NO_PROXY, null, new SocketTimeoutException());
        listener.connectStart(null, other, Proxy.NO_PROXY);
        listener.connectEnd(null, other, Proxy.NO_PROXY, null);
        assertFalse(fixed.fallback.prefersIpv4());
    }

    // Review probe: a network change, then a first IPv6 that refuses, a good second one and two silent IPv4.
    @Test
    public void afterANetworkChangeTheWorkerStillMeetsItsDeadline() throws Exception {
        learnBrokenIpv6(fixed);
        hosts.put(HOST, Arrays.asList(v6a, v6b, v4a, v4b));
        network(REFUSED, 20, SILENT, SILENT);
        assertEquals(TIMEOUT_MS + 20, fixed.call(HOST));
        assertConnects(v4a, v6a, v6b);
        assertTrue(TIMEOUT_MS + 20 < WORKER_DEADLINE_MS);
        // Paid once: the next calls are as without the fallback, even if the old evidence shows up again.
        for (int i = 0; i < 2; i++) {
            assertEquals(20, fixed.call(HOST));
            assertConnects(v6a, v6b);
            assertEquals(TIMEOUT_MS + 20, fixed.call("learn.example"));
            assertFalse(fixed.fallback.prefersIpv4());
        }
        // Later the evidence counts again.
        fixed.nowMs.addAndGet(Ipv6Fallback.REMEMBER_MS);
        learnBrokenIpv6(fixed);
    }

    // Review probe: IPv4 works on one port and refuses another, where IPv6 needs 2.65 s.
    @Test
    public void onePortDoesNotBreakAnother() throws Exception {
        hosts.put(HOST, Arrays.asList(v6a, v4a));
        network(2_650, 2_650, 20, 20);
        connectMs.put(v4a.getHostAddress() + "/8002", REFUSED);
        connectMs.put(v6a.getHostAddress() + "/8001", SILENT);
        assertEquals(TIMEOUT_MS + 20, fixed.get("http://" + HOST + ":8001/"));
        assertTrue(fixed.fallback.prefersIpv4());
        assertEquals(2_650, fixed.get("http://" + HOST + ":8002/"));
        assertConnects(v4a, v6a);
    }

    // Review probe: a stuck or cancelled call does not delay another host's call.
    @Test
    public void aStuckOrCancelledCallDoesNotAffectAnother() throws Exception {
        for (int state : new int[] { SILENT, CANCELLED }) {
            network(state, state, state, state);
            assertEquals(FAILED, fixed.tryCall(HOST));
            state(cdn6, 2_650);
            assertEquals(2_650, fixed.call(CDN));
            assertConnects(cdn6);
        }
    }

    @Test
    public void aNewNetworkWithSlowIpv4CostsOneCall() throws Exception {
        learnBrokenIpv6(fixed);
        network(20, 20, 5_000, 5_000);
        assertEquals(5_000, fixed.call(HOST));
        assertEquals(20, fixed.call(HOST));
        assertConnects(v6a);
    }

    @Test
    public void aReadFailureOverIpv4StopsThePreference() throws Exception {
        learnBrokenIpv6(fixed);
        fixed.client = fixed.client.newBuilder().readTimeout(200, TimeUnit.MILLISECONDS).build();
        try {
            fixed.get("http://" + HOST + "/stall");
            throw new AssertionError("expected a read timeout");
        } catch (SocketTimeoutException expected) {
            assertConnects(v4a);
        }
        assertFalse(fixed.fallback.prefersIpv4());
    }

    @Test
    public void aDroppedPostIsNotSentMoreOftenThanWithPlainOkHttp() throws Exception {
        learnBrokenIpv6(fixed);
        List<List<InetAddress>> orders = Arrays.asList(Arrays.asList(v6a, v4a), Arrays.asList(v6a, v6b, v4a, v4b));
        for (List<InetAddress> order : orders) {
            hosts.put(HOST, order);
            for (int ipv4 : new int[] { REFUSED, 20 }) {
                network(20, 20, ipv4, ipv4);
                int sent = 0;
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
                        if (network == plain) sent = posts.get();
                    }
                }
                assertEquals(sent, posts.get());
            }
        }
    }

    /**
     * Every combination of address states against plain OkHttp. Without a note nothing changes at all. With a note from
     * another network, whatever connected still connects and the only extra is the one IPv4 connect tried first: once if
     * it fails or is slow, otherwise at most QUICK_MS.
     */
    @Test
    public void neverWorseThanPlainOkHttpExceptForOneIpv4Connect() throws Exception {
        stopAtConnect = true;
        int[] states = { 20, 1_500, 3_000, 5_000, REFUSED, SILENT };
        List<List<InetAddress>> orders = Arrays.asList(
            Arrays.asList(v6a, v4a),
            Arrays.asList(v6a, v6b, v4a, v4b),
            Arrays.asList(v6a, v4a, v6b, v4b)
        );
        for (List<InetAddress> order : orders) {
            hosts.put(HOST, order);
            for (int a : states)
                for (int b : order.size() > 2 ? states : new int[] { 20 })
                    for (int c : states) {
                        for (int d : order.size() > 2 ? states : new int[] { 20 }) {
                            network(a, b, c, d);
                            String detail = order + " " + Arrays.asList(a, b, c, d);
                            Network fresh = new Network(true);
                            long before = plain.tryCall(HOST);
                            assertEquals(detail, before, fresh.tryCall(HOST));
                            assertEquals(detail, plain.connects, fresh.connects);

                            Network moved = new Network(true);
                            learnBrokenIpv6(moved);
                            int ipv4Ms = c == REFUSED ? 0 : Math.min(c, TIMEOUT_MS);
                            for (int call = 1; call <= 3; call++) {
                                long after = moved.tryCall(HOST);
                                String step = detail + " call " + call + ": " + before + " -> " + after;
                                assertEquals(step, before == FAILED, after == FAILED);
                                assertEquals(step, moved.connects.size(), new HashSet<>(moved.connects).size());
                                assertTrue(step, after <= before + ipv4Ms);
                                assertTrue(step, before > WORKER_DEADLINE_MS - TIMEOUT_MS || after <= WORKER_DEADLINE_MS);
                                boolean ipv4Failed = c == REFUSED || c == SILENT;
                                if (call > 1 && ipv4Failed) assertEquals(step, before, after);
                                if (!ipv4Failed) assertEquals(step, ipv4Ms, after);
                            }
                        }
                    }
        }
    }

    private SSLContext tls(KeyStore keys, char[] password) throws Exception {
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), trust(keys), null);
        return context;
    }

    private static X509TrustManager[] trust(KeyStore keys) throws Exception {
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keys);
        return new X509TrustManager[] { (X509TrustManager) trust.getTrustManagers()[0] };
    }

    /** A trusted certificate for one host name, made by the JDK's keytool so that no key is stored here. */
    private KeyStore certificate(String host) throws Exception {
        File file = new File(folder.getRoot(), host + ".p12");
        String keytool = System.getProperty("java.home") + "/bin/keytool";
        String arguments = "-genkeypair -alias a -keyalg EC -storetype PKCS12 -storepass changeit -dname CN=" + host;
        List<String> command = new ArrayList<>(Arrays.asList((keytool + "|" + arguments.replace(' ', '|')).split("\\|")));
        command.addAll(Arrays.asList("-ext", "san=dns:" + host, "-keystore", file.getPath()));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(folder.newFile()).start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(file)) {
            keys.load(in, "changeit".toCharArray());
        }
        return keys;
    }

    // Review probe: IPv4 accepts TCP, but its TLS fails.
    @Test
    public void onlyIpv4WithWorkingTlsCounts() throws Exception {
        char[] password = "changeit".toCharArray();
        KeyStore right = certificate(HOST);
        KeyStore wrong = certificate("other.example");
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("right", right.getCertificate("a"));
        trusted.setCertificateEntry("wrong", wrong.getCertificate("a"));
        int good = startServer(tls(right, password)).getPort();
        int otherName = startServer(tls(wrong, password)).getPort();
        int noTls = server.getPort();
        java.net.ServerSocket silentTls = new java.net.ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        SSLContext context = SSLContext.getInstance("TLS");
        X509TrustManager[] managers = trust(trusted);
        context.init(null, managers, null);
        for (Network network : Arrays.asList(plain, fixed)) {
            network.client = network.client
                .newBuilder()
                .sslSocketFactory(context.getSocketFactory(), managers[0])
                .readTimeout(1, TimeUnit.SECONDS)
                .build();
        }
        String url = "https://" + HOST + "/";
        hosts.put(HOST, Arrays.asList(v6a, v4a));
        serverPorts.put(v6a.getHostAddress(), good);

        try {
            // The reviewer's case: IPv6 needs 2.65 s and is simply used.
            network(2_650, 2_650, 20, 20);
            serverPorts.put(v4a.getHostAddress(), otherName);
            assertEquals(2_650, fixed.get(url));
            assertConnects(v6a);

            // IPv6 silent and IPv4 without working TLS: nothing learned.
            network(SILENT, SILENT, 20, 20);
            for (int bad : new int[] { otherName, noTls, silentTls.getLocalPort() }) {
                serverPorts.put(v4a.getHostAddress(), bad);
                assertGetFails(url);
                assertConnects(v6a, v4a);
                assertFalse(fixed.fallback.prefersIpv4());
            }

            // IPv6 whose TLS stalls or fails is not a silent route.
            network(20, 20, 20, 20);
            serverPorts.put(v4a.getHostAddress(), good);
            for (int bad : new int[] { noTls, silentTls.getLocalPort() }) {
                serverPorts.put(v6a.getHostAddress(), bad);
                fixed.get(url);
                assertFalse(fixed.fallback.prefersIpv4());
            }
            serverPorts.put(v6a.getHostAddress(), good);

            // With a note, broken IPv4 TLS falls back to IPv6 in the same call and ends the preference.
            for (int bad : new int[] { noTls, silentTls.getLocalPort() }) {
                fixed.nowMs.addAndGet(2 * Ipv6Fallback.REMEMBER_MS);
                learnBrokenIpv6(fixed);
                serverPorts.put(v4a.getHostAddress(), bad);
                fixed.get(url);
                assertFalse(fixed.fallback.prefersIpv4());
                fixed.get(url);
                assertConnects(v6a);
            }

            // OkHttp ends a call on a wrong certificate without trying other addresses, whichever comes first.
            fixed.nowMs.addAndGet(2 * Ipv6Fallback.REMEMBER_MS);
            learnBrokenIpv6(fixed);
            serverPorts.put(v4a.getHostAddress(), otherName);
            assertTrue(assertGetFails(url) instanceof SSLPeerUnverifiedException);
            assertConnects(v4a);
            // So that costs one call; the next one is as without the fallback.
            fixed.get(url);
            assertConnects(v6a);

            // Working TLS counts.
            fixed.nowMs.addAndGet(2 * Ipv6Fallback.REMEMBER_MS);
            network(SILENT, SILENT, 20, 20);
            serverPorts.put(v4a.getHostAddress(), good);
            fixed.get(url);
            assertTrue(fixed.fallback.prefersIpv4());
        } finally {
            silentTls.close();
        }
    }

    private IOException assertGetFails(String url) {
        try {
            fixed.get(url);
        } catch (IOException e) {
            return e;
        }
        throw new AssertionError("expected a failure");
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
            for (Future<Integer> code : codes) assertEquals(200, (int) code.get(30, TimeUnit.SECONDS));
        } finally {
            threads.shutdownNow();
        }
    }

    @Test
    public void everyUpdaterClientUsesTheFallbackUnlessOkHttpRacesAddresses() {
        OkHttpClient shared = DownloadService.sharedClient;
        EventListener.Factory listeners = shared.eventListenerFactory();
        assertEquals(!Ipv6Fallback.okHttpRacesAddresses(), shared.dns() instanceof Ipv6Fallback);
        // A listener set on the client later would replace this one and silently switch the fallback off.
        assertEquals(!Ipv6Fallback.okHttpRacesAddresses(), (Object) listeners == shared.dns());
        OkHttpClient derived = shared.newBuilder().connectTimeout(60, TimeUnit.SECONDS).build();
        assertSame(shared.dns(), derived.dns());
        assertSame(listeners, derived.eventListenerFactory());
    }
}
