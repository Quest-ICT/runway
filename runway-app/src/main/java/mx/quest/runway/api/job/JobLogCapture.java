package mx.quest.runway.api.job;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.LoggerFactory;

/**
 * Collects a job's {@code serverLog}: the <b>kernel's</b> log lines written on the job's
 * thread while it runs, at most {@link #MAX_LINES}, without stack traces.
 *
 * <p>Only loggers under {@code mx.quest.runway.} are taken. Plugins log under their own packages, and their text is
 * outside the kernel's promise that no secret reaches a log, so it is never forwarded to an API client. The lines
 * are best effort, for a person reading along; a program decides by the job's state and report.
 */
public class JobLogCapture {

    /** The most lines kept per job. */
    public static final int MAX_LINES = 200;

    private static final String KERNEL = "mx.quest.runway.";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
            .withZone(ZoneId.systemDefault());

    private final Map<String, List<String>> lines = new ConcurrentHashMap<>();

    /** Attaches the collecting appender to the root logger, when Logback is the logging system. */
    public JobLogCapture() {
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            Appender appender = new Appender();
            appender.setContext(context);
            appender.setName("runway-api-job-capture");
            appender.start();
            context.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(appender);
        }
    }

    /** Starts collecting for {@code jobId}. */
    void begin(String jobId) {
        lines.put(jobId, new ArrayList<>());
    }

    /** Stops collecting for {@code jobId} and returns what was collected. */
    List<String> end(String jobId) {
        List<String> collected = lines.remove(jobId);
        if (collected == null) {
            return List.of();
        }
        synchronized (collected) {
            return List.copyOf(collected);
        }
    }

    private final class Appender extends AppenderBase<ILoggingEvent> {
        @Override
        protected void append(ILoggingEvent event) {
            String jobId = event.getMDCPropertyMap().get(ApiJobScheduler.MDC_KEY);
            if (jobId == null || !event.getLoggerName().startsWith(KERNEL)) {
                return;
            }
            List<String> collected = lines.get(jobId);
            if (collected == null) {
                return;
            }
            synchronized (collected) {
                if (collected.size() < MAX_LINES) {
                    collected.add(TIME.format(Instant.ofEpochMilli(event.getTimeStamp())) + " " + event.getLevel()
                            + " " + shortName(event.getLoggerName()) + " - " + event.getFormattedMessage());
                }
            }
        }
    }

    private static String shortName(String logger) {
        int dot = logger.lastIndexOf('.');
        return dot < 0 ? logger : logger.substring(dot + 1);
    }
}
