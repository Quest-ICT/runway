package mx.quest.runway.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * The root logger's Default and a refusal by the logging system: ROOT cannot inherit, so Default gives it the
 * configured {@code logging.level.root} or INFO (never null, which Logback refuses for the root logger); and a level
 * the logging system refuses is not stored, so the screen and the store keep telling the truth.
 */
class LogLevelServiceTest {

    private static StandardEnvironment environment(Map<String, Object> properties) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", properties));
        return env;
    }

    /**
     * The access log (INFO) and the protection log (WARN) cannot be made quieter than they write, directly, through a
     * child or through a parent; the root never goes OFF but may be quieter.
     */
    @Test
    void theKeyLogsCannotBeSilenced() {
        StandardEnvironment env = environment(Map.of());
        LogLevelService service = new LogLevelService(mock(LoggingSystem.class), TestPlatformSettings.empty(),
                new HostSettings(env), env);
        Map<String, String> refused = Map.of("root", "OFF", "runway.access", "WARN", "runway.protect", "ERROR",
                "runway", "WARN", "runway.access.child", "OFF");
        refused.forEach((logger, level) -> {
            LogLevelService.Invalid invalid = assertThrows(LogLevelService.Invalid.class,
                    () -> service.check(logger, level), logger + " " + level);
            assertEquals("silenced", invalid.code());
        });
        assertEquals("INFO", service.check("runway.access", "info").level());
        assertEquals("WARN", service.check("runway.protect", "WARN").level());
        assertEquals("INFO", service.check("runway", "INFO").level());
        assertEquals("ERROR", service.check("ROOT", "ERROR").level());
        assertEquals("OFF", service.check("org.eclipse.jetty", "OFF").level());
    }

    /** A stored level that would silence a key log (an earlier release kept it, say) is raised at start. */
    @Test
    void aStoredLevelBelowTheFloorIsRaisedAtStartAndShown() {
        LoggingSystem logging = mock(LoggingSystem.class);
        StandardEnvironment env = environment(Map.of());
        PlatformSettingsStore platform = TestPlatformSettings.empty();
        Map<String, String> stored = Map.of("runway.access", "OFF", "runway", "ERROR", "runway.protect", "ERROR",
                "ROOT", "OFF", "org.eclipse.jetty", "OFF", "mx.quest", "DEBUG");
        platform.update(p -> p.withLogLevels(stored));
        LogLevelService service = new LogLevelService(logging, platform, new HostSettings(env), env);

        ch.qos.logback.classic.Logger log = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(LogLevelService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lines =
                new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        log.addAppender(lines);
        try {
            service.applyStored();
        } finally {
            log.detachAppender(lines);
        }

        verify(logging).setLogLevel("runway.access", LogLevel.INFO);
        verify(logging).setLogLevel("runway", LogLevel.INFO);
        verify(logging).setLogLevel("runway.protect", LogLevel.WARN);
        verify(logging).setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.ERROR);
        verify(logging).setLogLevel("org.eclipse.jetty", LogLevel.OFF);
        verify(logging).setLogLevel("mx.quest", LogLevel.DEBUG);
        List<String> warnings = lines.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
        assertEquals(4, warnings.size(), "one warning per raised logger: " + warnings);
        for (String logger : List.of("runway.access", "runway", "runway.protect", "ROOT")) {
            assertTrue(warnings.stream().anyMatch(w -> w.contains(" of " + logger + " ")), logger);
        }

        assertEquals(stored, platform.get().logLevels(), "the settings file is not rewritten");
        Map<String, String> raised = new java.util.HashMap<>();
        service.rows().forEach(row -> {
            assertEquals(stored.get(row.name()), row.chosen(), "what is stored is shown as stored");
            if (row.raisedTo() != null) {
                raised.put(row.name(), row.raisedTo());
            }
        });
        assertEquals(Map.of("runway.access", "INFO", "runway", "INFO", "runway.protect", "WARN", "ROOT", "ERROR"),
                raised);
    }

    @Test
    void aChangeThatCannotBeStoredGoesBackToTheRaisedLevelNotTheStoredOne() {
        LoggingSystem logging = mock(LoggingSystem.class);
        StandardEnvironment env = environment(Map.of());
        PlatformSettingsStore stored = TestPlatformSettings.empty();
        stored.update(p -> p.withLogLevels(Map.of("runway.access", "OFF")));
        PlatformSettingsStore platform = mock(PlatformSettingsStore.class);
        when(platform.get()).thenReturn(stored.get());
        when(platform.update(any())).thenThrow(new java.io.UncheckedIOException(new java.io.IOException("read-only")));
        LogLevelService service = new LogLevelService(logging, platform, new HostSettings(env), env);
        assertThrows(java.io.UncheckedIOException.class, () -> service.set("runway.access", "DEBUG"));
        verify(logging).setLogLevel("runway.access", LogLevel.INFO);
        verify(logging, never()).setLogLevel("runway.access", LogLevel.OFF);
    }

    /** At most {@value LogLevelService#MAX_STORED} loggers keep a level; changing or clearing one still works. */
    @Test
    void theNumberOfStoredLoggersIsCapped() {
        StandardEnvironment env = environment(Map.of());
        PlatformSettingsStore platform = TestPlatformSettings.empty();
        LogLevelService service = new LogLevelService(mock(LoggingSystem.class), platform, new HostSettings(env), env);
        for (int i = 0; i < LogLevelService.MAX_STORED; i++) {
            service.set("com.example.l" + i, "DEBUG");
        }
        LogLevelService.Invalid refused = assertThrows(LogLevelService.Invalid.class,
                () -> service.set("com.example.one.more", "DEBUG"));
        assertEquals("tooMany", refused.code());
        service.set("com.example.l0", "WARN");
        service.set("com.example.l1", null);
        service.set("com.example.one.more", "DEBUG");
        assertEquals(LogLevelService.MAX_STORED, platform.get().logLevels().size());
    }

    @Test
    void rootBackToDefaultIsInfoWhenNothingIsConfigured() {
        LoggingSystem logging = mock(LoggingSystem.class);
        StandardEnvironment env = environment(Map.of());
        PlatformSettingsStore platform = TestPlatformSettings.empty();
        LogLevelService service = new LogLevelService(logging, platform, new HostSettings(env), env);

        service.set("ROOT", "WARN");
        assertEquals("WARN", platform.get().logLevels().get("ROOT"));
        service.set("ROOT", "");

        verify(logging).setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.WARN);
        verify(logging).setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.INFO);
        assertTrue(platform.get().logLevels().isEmpty(), "Default removes the stored level");
    }

    @Test
    void rootDefaultReadsTheLowerCaseConfigurationKey() {
        StandardEnvironment env = environment(Map.of("logging.level.root", "warn"));
        LogLevelService service = new LogLevelService(mock(LoggingSystem.class), TestPlatformSettings.empty(),
                new HostSettings(env), env);
        assertEquals(LogLevel.WARN, service.configured("ROOT"));
        assertNull(service.configured("mx.quest.runway.page"), "any other logger still inherits");
    }

    @Test
    void aLevelTheLoggingSystemRefusesIsNotStored() {
        LoggingSystem logging = mock(LoggingSystem.class);
        doThrow(new IllegalArgumentException("refused")).when(logging).setLogLevel(anyString(), any());
        StandardEnvironment env = environment(Map.of());
        PlatformSettingsStore platform = TestPlatformSettings.empty();
        LogLevelService service = new LogLevelService(logging, platform, new HostSettings(env), env);

        assertThrows(IllegalArgumentException.class, () -> service.set("mx.quest.runway.page", "DEBUG"));
        assertTrue(platform.get().logLevels().isEmpty(), "nothing is kept for a level that was not applied");
    }

    @Test
    void rootInAnyCaseIsTheRootLoggerAndDefaultRemovesIt() {
        LoggingSystem logging = mock(LoggingSystem.class);
        StandardEnvironment env = environment(Map.of());
        PlatformSettingsStore platform = TestPlatformSettings.empty();
        LogLevelService service = new LogLevelService(logging, platform, new HostSettings(env), env);

        service.set("root", "WARN");
        assertEquals(Map.of("ROOT", "WARN"), platform.get().logLevels(), "stored under one spelling");
        service.set("Root", "");

        verify(logging).setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.WARN);
        verify(logging).setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.INFO);
        assertTrue(platform.get().logLevels().isEmpty());
    }

    @Test
    void aHandWrittenLowerCaseRootNeitherBeatsTheConsolesNorSurvivesDefault() {
        LoggingSystem logging = mock(LoggingSystem.class);
        StandardEnvironment env = environment(Map.of());
        PlatformSettingsStore platform = TestPlatformSettings.empty();
        platform.update(p -> p.withLogLevels(Map.of("ROOT", "INFO", "root", "OFF")));
        LogLevelService service = new LogLevelService(logging, platform, new HostSettings(env), env);

        service.applyStored();
        verify(logging).setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.INFO);
        verify(logging, never()).setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.OFF);

        service.set("ROOT", "");
        assertTrue(platform.get().logLevels().isEmpty(), "Default removes every spelling of root");
    }

    @Test
    void aLevelThatCannotBeStoredIsTakenBack() {
        LoggingSystem logging = mock(LoggingSystem.class);
        StandardEnvironment env = environment(Map.of());
        PlatformSettingsStore platform = mock(PlatformSettingsStore.class);
        when(platform.get()).thenReturn(TestPlatformSettings.empty().get());
        when(platform.update(any())).thenThrow(new java.io.UncheckedIOException(new java.io.IOException("read-only")));
        LogLevelService service = new LogLevelService(logging, platform, new HostSettings(env), env);

        assertThrows(java.io.UncheckedIOException.class, () -> service.set("mx.quest.runway.backup", "DEBUG"));
        InOrder order = inOrder(logging);
        order.verify(logging).setLogLevel("mx.quest.runway.backup", LogLevel.DEBUG);
        order.verify(logging).setLogLevel("mx.quest.runway.backup", null);
    }

    @Test
    void aHandWrittenEmptyLevelDoesNotMakeThePlatformFileUnreadable() {
        java.util.Map<String, String> levels = new java.util.HashMap<>();
        levels.put("ROOT", null);
        levels.put("mx.quest", "DEBUG");
        PlatformSettingsStore platform = TestPlatformSettings.empty();
        platform.update(p -> p.withLogLevels(levels));
        assertEquals(Map.of("mx.quest", "DEBUG"), platform.get().logLevels());
    }
}
