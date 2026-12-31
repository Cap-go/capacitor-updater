package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import android.system.Os;
import android.webkit.WebView;
import com.getcapacitor.Bridge;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ManifestRuntimePerfFixesTest {

    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    private static final String SHA_A = "a".repeat(64);

    @After
    public void tearDown() {
        CryptoCipher.setLogger(null);
        DownloadService.updateUserAgent("unknown", "unknown", "unknown");
    }

    @Test
    public void cacheReuseRejectsTruncatedReplacement() throws Exception {
        final File cacheDir = temporary.newFolder("cache");
        final File destDir = temporary.newFolder("dest");
        final DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        final String hash = "089001a35679a33ef3db0ca350db9b9a2f0136e0e327577b04b3b98127470961";
        final File source = new File(cacheDir, hash + "_late.js");
        final File dest = new File(destDir, "late.js");

        // A second updater publishes the verified file after the initial directory scan.
        assertEquals(0, cacheDir.list().length);
        Files.writeString(source.toPath(), "late");
        try (var osMock = mockStatic(Os.class)) {
            osMock
                .when(() -> Os.link(anyString(), anyString()))
                .thenAnswer((inv) -> {
                    Files.createLink(Path.of(inv.getArgument(1, String.class)), Path.of(inv.getArgument(0, String.class)));
                    return null;
                });

            assertTrue(worker.tryCopyFromCache(source, dest, hash, () -> false));
            assertEquals("late", Files.readString(dest.toPath()));
            assertTrue(Files.isSameFile(source.toPath(), dest.toPath()));

            Files.delete(source.toPath());
            Files.createFile(source.toPath());
            final File rejected = new File(destDir, "rejected.js");
            assertFalse(worker.tryCopyFromCache(source, rejected, hash, () -> false));
            assertFalse(rejected.exists());
        }
    }

    @Test
    public void cachedUserAgentUpdatesOnInputChangesAndPreservesSanitization() {
        DownloadService.updateUserAgent("com.example.app", "8.1.0", "15");
        assertEquals(DownloadService.buildUserAgent("com.example.app", "8.1.0", "15"), DownloadService.currentUserAgent());
        assertEquals("CapacitorUpdater/8.1.0 (com.example.app) android/15", DownloadService.currentUserAgent());

        DownloadService.updateUserAgent(" com.example\r\napp\u0007 ", "\t8.2.0\n", "16\u0000");
        assertEquals(
            DownloadService.buildUserAgent(" com.example\r\napp\u0007 ", "\t8.2.0\n", "16\u0000"),
            DownloadService.currentUserAgent()
        );
        assertEquals("CapacitorUpdater/8.2.0 (com.exampleapp) android/16", DownloadService.currentUserAgent());

        DownloadService.updateUserAgent(null, "", "   ");
        assertEquals("CapacitorUpdater/unknown (unknown) android/unknown", DownloadService.currentUserAgent());
    }

    @Test
    public void logChecksumInfoPreservesErrorAtInfoAndFullMessagesAtDebug() {
        final List<String> infoLogs = new ArrayList<>();
        final Logger infoLogger = capturingLogger(Logger.LogLevel.info, infoLogs);
        CryptoCipher.setLogger(infoLogger);

        CryptoCipher.logChecksumInfo("Expected", SHA_A);
        CryptoCipher.logChecksumInfo("Expected", "");
        CryptoCipher.logChecksumInfo("Expected", null);
        assertTrue("Valid 64-char and empty checksums must not log at INFO", infoLogs.isEmpty());

        CryptoCipher.logChecksumInfo("Expected", "deadbeef");
        assertEquals(1, infoLogs.size());
        assertTrue(infoLogs.get(0).contains("console.error("));
        assertTrue(infoLogs.get(0).contains("Unknown checksum algorithm detected"));

        final List<String> debugLogs = new ArrayList<>();
        final Logger debugLogger = capturingLogger(Logger.LogLevel.debug, debugLogs);
        CryptoCipher.setLogger(debugLogger);

        CryptoCipher.logChecksumInfo("Expected", SHA_A);
        CryptoCipher.logChecksumInfo("Expected", "");
        CryptoCipher.logChecksumInfo("Expected", "deadbeef");

        assertEquals(5, debugLogs.size());
        assertTrue(debugLogs.get(0).contains("Expected: SHA-256 hex format (length: 64 chars)"));
        assertTrue(debugLogs.get(1).contains("Expected: empty hex format (length: 0 chars)"));
        assertTrue(debugLogs.get(2).contains("Expected: unknown (8 hex chars) hex format (length: 8 chars)"));
        assertTrue(debugLogs.get(3).contains("Unknown checksum algorithm detected"));
        assertTrue(debugLogs.get(4).contains("Char count: 8, Expected: 64 (SHA-256)"));
    }

    private static Logger capturingLogger(final Logger.LogLevel level, final List<String> captured) {
        final Bridge bridge = mock(Bridge.class);
        final WebView webView = mock(WebView.class);
        when(bridge.getWebView()).thenReturn(webView);
        doAnswer((inv) -> {
            captured.add(inv.getArgument(0));
            return null;
        })
            .when(bridge)
            .eval(any(String.class), isNull());
        final Logger logger = new Logger("CapgoUpdaterTest", new Logger.Options(level, null, false));
        logger.setBridge(bridge);
        return logger;
    }
}
