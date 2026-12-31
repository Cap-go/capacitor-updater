package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.webkit.WebView;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

public class ConsumerRulesTest {

    private static String loadConsumerRulesWithoutComments() throws IOException {
        File rulesFile = new File("consumer-rules.pro");
        if (!rulesFile.exists()) {
            rulesFile = new File("android/consumer-rules.pro");
        }
        assertTrue("consumer-rules.pro should exist at " + rulesFile.getPath(), rulesFile.exists());

        final StringBuilder stripped = new StringBuilder();
        for (final String line : Files.readAllLines(rulesFile.toPath(), StandardCharsets.UTF_8)) {
            final int commentIndex = line.indexOf('#');
            final String withoutComment = commentIndex >= 0 ? line.substring(0, commentIndex) : line;
            stripped.append(withoutComment).append('\n');
        }
        return stripped.toString();
    }

    private static String extractRuleBlock(final String rules, final String header) {
        final Pattern pattern = Pattern.compile(Pattern.quote(header) + "\\s*\\{([^}]*)\\}");
        final Matcher matcher = pattern.matcher(rules);
        assertTrue("Missing keep rule block for: " + header, matcher.find());
        return matcher.group(1).replaceAll("\\s+", " ").trim();
    }

    @Test
    public void documentStartKeepRulesMatchRuntimeWebKitSignatures() throws Exception {
        final String rules = loadConsumerRulesWithoutComments();

        final ClassLoader classLoader = ConsumerRulesTest.class.getClassLoader();

        // WebViewFeature
        final Class<?> webViewFeature = Class.forName("androidx.webkit.WebViewFeature", false, classLoader);
        final Field documentStartField = webViewFeature.getField("DOCUMENT_START_SCRIPT");
        final int fieldModifiers = documentStartField.getModifiers();
        assertTrue(Modifier.isPublic(fieldModifiers));
        assertTrue(Modifier.isStatic(fieldModifiers));
        assertTrue(Modifier.isFinal(fieldModifiers));
        assertEquals(String.class, documentStartField.getType());

        final Method isFeatureSupported = webViewFeature.getMethod("isFeatureSupported", String.class);
        final int supportedModifiers = isFeatureSupported.getModifiers();
        assertTrue(Modifier.isPublic(supportedModifiers));
        assertTrue(Modifier.isStatic(supportedModifiers));
        assertEquals(boolean.class, isFeatureSupported.getReturnType());

        final String webViewFeatureBlock = extractRuleBlock(rules, "-keep class androidx.webkit.WebViewFeature");
        assertTrue(
            "Expected DOCUMENT_START_SCRIPT keep rule, got: " + webViewFeatureBlock,
            webViewFeatureBlock.contains("public static final java.lang.String DOCUMENT_START_SCRIPT;")
        );
        assertTrue(
            "Expected isFeatureSupported keep rule, got: " + webViewFeatureBlock,
            webViewFeatureBlock.contains("public static boolean isFeatureSupported(java.lang.String);")
        );

        // WebViewCompat
        final Class<?> webViewCompat = Class.forName("androidx.webkit.WebViewCompat", false, classLoader);
        final Method addScript = webViewCompat.getMethod("addDocumentStartJavaScript", WebView.class, String.class, Set.class);
        final int addScriptModifiers = addScript.getModifiers();
        assertTrue(Modifier.isPublic(addScriptModifiers));
        assertTrue(Modifier.isStatic(addScriptModifiers));
        final String expectedReturnType = addScript.getReturnType().getName();
        assertEquals("androidx.webkit.ScriptHandler", expectedReturnType);

        final String webViewCompatBlock = extractRuleBlock(rules, "-keep class androidx.webkit.WebViewCompat");
        assertTrue(
            "Expected addDocumentStartJavaScript keep rule returning " + expectedReturnType + ", got: " + webViewCompatBlock,
            webViewCompatBlock.contains(
                "public static " +
                    expectedReturnType +
                    " addDocumentStartJavaScript(android.webkit.WebView, java.lang.String, java.util.Set);"
            )
        );
        assertFalse(
            "WebViewCompat rule must not declare void return type: " + webViewCompatBlock,
            webViewCompatBlock.contains("void addDocumentStartJavaScript(")
        );

        // ScriptHandler
        final Class<?> scriptHandler = Class.forName("androidx.webkit.ScriptHandler", false, classLoader);
        // An abstract class in the androidx.webkit of older Capacitor lines, an interface later; R8 matches both.
        assertTrue(Modifier.isAbstract(scriptHandler.getModifiers()));
        final Method removeMethod = scriptHandler.getMethod("remove");
        assertTrue(Modifier.isPublic(removeMethod.getModifiers()));
        assertEquals(void.class, removeMethod.getReturnType());

        final String scriptHandlerBlock = extractRuleBlock(rules, "-keepclassmembers class * implements androidx.webkit.ScriptHandler");
        assertTrue(
            "Expected ScriptHandler.remove() keep rule, got: " + scriptHandlerBlock,
            scriptHandlerBlock.contains("public void remove();")
        );
    }
}
