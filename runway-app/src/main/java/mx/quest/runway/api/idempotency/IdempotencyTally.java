package mx.quest.runway.api.idempotency;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * How many {@code Idempotency-Key} records each token holds, so that one token cannot fill the disk with them.
 *
 * <p>One file per token and UTC day, whose <b>length</b> is the number of records kept that day: a record adds one
 * byte. Counting is then a few file sizes, never a walk over the records, and appending needs no lock, so it holds
 * across a restart, a crash (a record cut short is simply not counted) and cluster nodes sharing the folder. A day
 * counts until every record of it is past {@link IdempotencyService#RETENTION}. Records written before this tally
 * existed are not counted; they expire on their own.
 */
final class IdempotencyTally {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyTally.class);
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final byte[] ONE = {'.'};
    /** How many days back a record can still be kept: the retention's days, and the day it started in. */
    private static final int DAYS = (int) IdempotencyService.RETENTION.toDays();

    private final Path directory;
    private final int cap;
    private final Clock clock;

    IdempotencyTally(Path directory, int cap, Clock clock) {
        this.directory = directory;
        this.cap = cap;
        this.clock = clock;
    }

    /** Counts one kept record. Never fails the call it counts: the operation has already run. */
    void add(String tokenId) {
        try {
            Files.createDirectories(directory);
            Files.write(file(tokenId, today()), ONE, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("cannot count an idempotency record: {}", e.toString());
        }
    }

    /** When the token holds as many records as it may: how long until enough of them expire. Empty: it has room. */
    Optional<Duration> full(String tokenId) {
        LocalDate today = today();
        long[] kept = new long[DAYS + 1];
        long total = 0;
        for (int back = 0; back <= DAYS; back++) {
            kept[back] = size(file(tokenId, today.minusDays(back)));
            total += kept[back];
        }
        if (total < cap) {
            return Optional.empty();
        }
        int back = DAYS;
        while (back > 0 && total - kept[back] >= cap) {
            total -= kept[back--];
        }
        Instant room = today.minusDays(back).plusDays(DAYS + 1L).atStartOfDay(ZoneOffset.UTC).toInstant();
        return Optional.of(Duration.between(clock.instant(), room));
    }

    /** Deletes the days that no longer count. */
    void prune() throws IOException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        LocalDate oldest = today().minusDays(DAYS);
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                try {
                    if (LocalDate.parse(name.substring(name.lastIndexOf('.') + 1)).isBefore(oldest)) {
                        Files.deleteIfExists(file);
                    }
                } catch (DateTimeParseException notOurs) {
                    log.debug("not a tally file: {}", file);
                }
            }
        }
    }

    private Path file(String tokenId, LocalDate day) {
        String owner = SAFE.matcher(tokenId).matches() ? tokenId : IdempotencyService.sha256(tokenId);
        return directory.resolve(owner + "." + day);
    }

    private static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException absent) {
            return 0;
        }
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
