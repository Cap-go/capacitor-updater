package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

public class WorkDatabaseConsumerRulesTest {

    private static String loadConsumerRulesWithoutComments() throws Exception {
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

    @Test
    public void roomDatabaseNoArgConstructorRulePreservesWorkDatabaseImpl() throws Exception {
        final String rules = loadConsumerRulesWithoutComments();
        final Pattern pattern = Pattern.compile("-keep\\s+class\\s+\\*\\s+extends\\s+androidx\\.room\\.RoomDatabase\\s*\\{([^}]*)\\}");
        final Matcher matcher = pattern.matcher(rules);
        assertTrue("Missing R8 keep rule for RoomDatabase subclass constructors", matcher.find());

        final String members = matcher.group(1).replaceAll("\\s+", " ").trim();
        assertTrue("Expected <init>(); member rule for RoomDatabase subclasses, got: " + members, members.contains("<init>();"));

        final ClassLoader classLoader = WorkDatabaseConsumerRulesTest.class.getClassLoader();
        final Class<?> roomDatabase = Class.forName("androidx.room.RoomDatabase", false, classLoader);
        final Class<?> workDatabaseImpl = Class.forName("androidx.work.impl.WorkDatabase_Impl", false, classLoader);
        assertTrue("WorkDatabase_Impl should extend RoomDatabase", roomDatabase.isAssignableFrom(workDatabaseImpl));
        final Constructor<?> constructor = workDatabaseImpl.getDeclaredConstructor();
        assertEquals(0, constructor.getParameterCount());
    }
}
