package mx.quest.runway.api.job;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Job records, one file each under {@code external/api-jobs/}, kept for
 * {@link #RETENTION}. Writes are atomic per file; a job is written by the one thread running it, and by the request
 * that queued it before that.
 */
public class ApiJobStore {

    /** The directory under the external directory. */
    public static final String DIRECTORY = "api-jobs";

    /** How long an ended job's record is kept. */
    public static final Duration RETENTION = Duration.ofDays(7);

    private static final Pattern ID = Pattern.compile("j_[A-Za-z0-9]{22}");
    private static final Logger log = LoggerFactory.getLogger(ApiJobStore.class);

    private final Path directory;
    private final YamlStore yaml;

    public ApiJobStore(StorageLayout layout, YamlStore yaml) {
        this.directory = layout.external().resolve(DIRECTORY);
        this.yaml = yaml;
    }

    /** Writes the job's record. */
    public void save(ApiJob job) {
        try {
            Files.createDirectories(directory);
            yaml.write(file(job.id()), job);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write job " + job.id(), e);
        }
    }

    /** The job with this id. An id of the wrong shape finds nothing. */
    public Optional<ApiJob> find(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            return Optional.empty();
        }
        try {
            return yaml.read(file(id), ApiJob.class);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read job " + id, e);
        }
    }

    /** Every job record, newest first. Unreadable files are skipped. */
    public List<ApiJob> all() {
        List<ApiJob> jobs = new ArrayList<>();
        if (!Files.isDirectory(directory)) {
            return jobs;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "j_*.yml")) {
            for (Path file : stream) {
                try {
                    yaml.read(file, ApiJob.class).ifPresent(jobs::add);
                } catch (IOException | RuntimeException unreadable) {
                    log.debug("skipping unreadable job record {}", file);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + directory, e);
        }
        jobs.sort(Comparator.comparing(ApiJob::queuedAt, Comparator.nullsLast(Comparator.naturalOrder())).reversed());
        return jobs;
    }

    /** Deletes the records of jobs that ended more than {@link #RETENTION} ago. */
    public int prune(OffsetDateTime now) {
        int removed = 0;
        for (ApiJob job : all()) {
            if (job.ended() && job.endedAt() != null
                    && OffsetDateTime.parse(job.endedAt()).isBefore(now.minus(RETENTION))) {
                try {
                    Files.deleteIfExists(file(job.id()));
                    removed++;
                } catch (IOException e) {
                    log.warn("cannot delete expired job record {}: {}", job.id(), e.toString());
                }
            }
        }
        return removed;
    }

    private Path file(String id) {
        return directory.resolve(id + ".yml");
    }
}
