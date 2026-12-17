package mx.quest.runway.api.upload;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.RunwayApiProperties;
import mx.quest.runway.storage.OwnerOnlyFiles;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Upload sessions for the admin API: a file sent in chunks, resumable, checked by
 * size and SHA-256, and staged apart from everything else.
 *
 * <ul>
 *   <li><b>Staged</b> as {@code external/api-uploads/<id>.part} (owner-only), renamed {@code <id>.bin} when complete.
 *       An uploaded backup <b>never</b> enters a site's stored-backup list: it is consumed by id by the operation
 *       that needs it and then deleted.</li>
 *   <li><b>Owned</b> by the token and realm (and site) that opened it; nobody else may send to it, read it or use it.
 *       Opening one needs the permission of the operation that will consume it (the controller checks).</li>
 *   <li><b>Bounded:</b> a per-kind cap ({@code runway.api.max-upload-bytes.*}) checked at opening and on every chunk;
 *       chunks of at most {@link #MAX_CHUNK}; at most {@link #MAX_OPEN_PER_TOKEN} open sessions per token; free disk
 *       checked at opening.</li>
 *   <li><b>Expiring:</b> a session not consumed within {@link #TTL} is deleted, at the next opening or start-up (the
 *       kernel schedules nothing by default).</li>
 * </ul>
 */
@Service
public class UploadService {

    /** The kinds a platform token may upload. */
    public static final Set<String> PLATFORM_KINDS = Set.of("backup", "plugin", "site-template");

    /** The kinds a site token may upload. */
    public static final Set<String> SITE_KINDS = Set.of("backup", "static-file", "document", "icon-svg");

    /** The largest chunk one {@code PUT} may carry. */
    public static final long MAX_CHUNK = 64L * 1024 * 1024;

    /** How many sessions one token may have open at once. */
    public static final int MAX_OPEN_PER_TOKEN = 4;

    /** How long a session lives before it is deleted unused. */
    public static final Duration TTL = Duration.ofHours(24);

    /** Free disk kept beyond the file's size when a session is opened. */
    static final long DISK_MARGIN = 256L * 1024 * 1024;

    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)");
    private static final Pattern ID = Pattern.compile("u_[A-Za-z0-9]{22}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Logger log = LoggerFactory.getLogger(UploadService.class);

    private final Path directory;
    private final YamlStore yaml;
    private final RunwayApiProperties properties;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public UploadService(StorageLayout layout, YamlStore yaml, RunwayApiProperties properties) {
        this.directory = layout.external().resolve("api-uploads");
        this.yaml = yaml;
        this.properties = properties;
    }

    /**
     * Opens a session.
     *
     * @param owner the token opening it (only it may use the session)
     * @param realm {@code platform} or {@code site}
     * @param site  the site of a site token, else {@code null}
     * @throws ApiException {@code 400 upload.invalid-kind}, {@code upload.invalid-size}, {@code upload.invalid-sha256};
     *                      {@code 413 upload.too-large}; {@code 429 upload.too-many-open}; {@code 507 upload.no-space}
     */
    public Upload open(String owner, String realm, String site, String kind, long size, String sha256) {
        Set<String> kinds = "site".equals(realm) ? SITE_KINDS : PLATFORM_KINDS;
        if (kind == null || !kinds.contains(kind)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "upload.invalid-kind", "The kind must be one of "
                    + kinds.stream().sorted().toList() + " for this realm.", "kind", Map.of());
        }
        long cap = properties.getMaxUploadBytes().forKind(kind);
        if (size < 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "upload.invalid-size",
                    "The size is the file's length in bytes and must be at least 1.", "size", Map.of());
        }
        if (size > cap) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "upload.too-large", "A " + kind + " upload may be "
                    + "at most " + cap + " bytes (runway.api.max-upload-bytes." + kind + ").", "size", Map.of());
        }
        if (sha256 == null || !SHA256.matcher(sha256).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "upload.invalid-sha256",
                    "Send the file's SHA-256 as 64 lower-case hex characters.", "sha256", Map.of());
        }
        sweep();
        long open = all().stream().filter(u -> u.owner().equals(owner) && !u.complete()).count();
        if (open >= MAX_OPEN_PER_TOKEN) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "upload.too-many-open", "This token has "
                    + MAX_OPEN_PER_TOKEN + " uploads open. Complete or delete one first.");
        }
        try {
            Files.createDirectories(directory);
            if (Files.getFileStore(directory).getUsableSpace() < size + DISK_MARGIN) {
                throw new ApiException(HttpStatus.INSUFFICIENT_STORAGE, "upload.no-space",
                        "The server does not have room for this file right now.");
            }
            String id = newId();
            Path part = directory.resolve(id + ".part");
            Files.createFile(part);
            OwnerOnlyFiles.restrictToOwner(part);
            Upload upload = new Upload(id, kind, realm, site, owner, size, sha256, now(),
                    now(OffsetDateTime.now().plus(TTL)), List.of(), false);
            save(upload);
            return upload;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot open an upload session", e);
        }
    }

    /** The session, if {@code owner} owns it in this realm and site. Others see nothing, as if it did not exist. */
    public Upload find(String owner, String realm, String site, String id) {
        return load(id).filter(u -> u.owner().equals(owner) && u.realm().equals(realm)
                        && java.util.Objects.equals(u.site(), site))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "upload.not-found",
                        "No upload with this id is open for this token."));
    }

    /**
     * Writes one chunk, given as {@code Content-Range: bytes a-b/total}.
     *
     * @throws ApiException {@code 400 upload.invalid-range}, {@code 413 upload.chunk-too-large}, {@code 409
     *                      upload.complete}, {@code 400 upload.short-chunk}
     */
    public Upload write(String owner, String realm, String site, String id, String contentRange, InputStream body) {
        synchronized (lockFor(id)) {
            Upload upload = find(owner, realm, site, id);
            if (upload.complete()) {
                throw new ApiException(HttpStatus.CONFLICT, "upload.complete",
                        "This upload is complete; it takes no more chunks.");
            }
            long[] range = parseRange(contentRange, upload.size());
            long length = range[1] - range[0] + 1;
            if (length > MAX_CHUNK) {
                throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "upload.chunk-too-large",
                        "A chunk may be at most " + MAX_CHUNK + " bytes.");
            }
            Path part = directory.resolve(id + ".part");
            try (FileChannel channel = FileChannel.open(part, StandardOpenOption.WRITE)) {
                long written = copy(body, channel, range[0], length);
                if (written != length) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "upload.short-chunk", "The body carried "
                            + written + " bytes but Content-Range announced " + length + ". Send the chunk again.");
                }
            } catch (IOException e) {
                throw new UncheckedIOException("cannot write an upload chunk", e);
            }
            Upload updated = upload.withReceived(Ranges.add(upload.received(), range[0], range[1]));
            save(updated);
            return updated;
        }
    }

    /**
     * Completes a session: every byte must have arrived and the SHA-256 must match.
     *
     * @throws ApiException {@code 409 upload.incomplete} (with the missing ranges), {@code 422
     *                      upload.checksum-mismatch}
     */
    public Upload complete(String owner, String realm, String site, String id) {
        synchronized (lockFor(id)) {
            Upload upload = find(owner, realm, site, id);
            if (upload.complete()) {
                return upload;
            }
            List<String> missing = Ranges.missing(upload.received(), upload.size());
            if (!missing.isEmpty()) {
                throw new ApiException(HttpStatus.CONFLICT, "upload.incomplete", "Some bytes have not arrived yet. "
                        + "Send the missing ranges, then complete again.", null, Map.of("missing", missing));
            }
            Path part = directory.resolve(id + ".part");
            String actual = sha256(part);
            if (!actual.equals(upload.sha256())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "upload.checksum-mismatch",
                        "The file's SHA-256 does not match the one given when the upload was opened. Delete the "
                                + "upload and send the file again.");
            }
            try {
                Files.move(part, directory.resolve(id + ".bin"), StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                throw new UncheckedIOException("cannot complete an upload", e);
            }
            Upload done = upload.completed();
            save(done);
            return done;
        }
    }

    /**
     * The completed file of an upload, for the operation that consumes it. The caller deletes the session with
     * {@link #delete} when its job ends.
     *
     * @throws ApiException {@code 404 upload.not-found}, {@code 409 upload.not-complete}, {@code 400 upload.wrong-kind}
     */
    public Path consume(String owner, String realm, String site, String id, String kind) {
        Upload upload = find(owner, realm, site, id);
        if (!upload.kind().equals(kind)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "upload.wrong-kind", "The upload holds a "
                    + upload.kind() + ", not a " + kind + ".", "upload", Map.of());
        }
        if (!upload.complete()) {
            throw new ApiException(HttpStatus.CONFLICT, "upload.not-complete",
                    "Complete the upload before using it.", "upload", Map.of());
        }
        return directory.resolve(id + ".bin");
    }

    /** Deletes a session and its file. Unknown ids are ignored. */
    public void delete(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            return;
        }
        synchronized (lockFor(id)) {
            for (String suffix : List.of(".part", ".bin", ".yml")) {
                try {
                    Files.deleteIfExists(directory.resolve(id + suffix));
                } catch (IOException e) {
                    log.warn("cannot delete upload file {}{}: {}", id, suffix, e.toString());
                }
            }
            locks.remove(id);
        }
    }

    /** Deletes sessions past their expiry. */
    /** Sweeps once when the application is ready, so a restart clears what expired while it was down. */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void sweepAtStart() {
        try {
            sweep();
        } catch (RuntimeException e) {
            log.warn("could not sweep the admin API's uploads at start-up: {}", e.toString());
        }
    }

    public void sweep() {
        OffsetDateTime now = OffsetDateTime.now();
        for (Upload upload : all()) {
            if (OffsetDateTime.parse(upload.expires()).isBefore(now)) {
                delete(upload.id());
            }
        }
        sweepOrphans();
    }

    /**
     * Deletes staged files that have no record (a crash between creating the {@code .part} and writing its record)
     * once they are older than {@link #TTL}, so they cannot fill the disk unseen.
     */
    private void sweepOrphans() {
        if (!Files.isDirectory(directory)) {
            return;
        }
        java.time.Instant cutoff = java.time.Instant.now().minus(TTL);
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "u_*.{part,bin}")) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                Path record = directory.resolve(name.substring(0, name.lastIndexOf('.')) + ".yml");
                if (!Files.exists(record) && Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (IOException | RuntimeException e) {
            log.debug("could not sweep orphan uploads: {}", e.toString());
        }
    }

    private List<Upload> all() {
        List<Upload> uploads = new ArrayList<>();
        if (!Files.isDirectory(directory)) {
            return uploads;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "u_*.yml")) {
            for (Path file : stream) {
                try {
                    yaml.read(file, Upload.class).ifPresent(uploads::add);
                } catch (IOException | RuntimeException unreadable) {
                    log.debug("skipping unreadable upload record {}", file);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list uploads", e);
        }
        return uploads;
    }

    private Optional<Upload> load(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            return Optional.empty();
        }
        try {
            return yaml.read(directory.resolve(id + ".yml"), Upload.class);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read upload " + id, e);
        }
    }

    private void save(Upload upload) {
        try {
            Path file = directory.resolve(upload.id() + ".yml");
            yaml.write(file, upload);
            OwnerOnlyFiles.restrictToOwner(file);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write upload " + upload.id(), e);
        }
    }

    private Object lockFor(String id) {
        return locks.computeIfAbsent(id, k -> new Object());
    }

    static long[] parseRange(String header, long size) {
        Matcher m = header == null ? null : RANGE.matcher(header.trim());
        if (m == null || !m.matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "upload.invalid-range",
                    "Send the header 'Content-Range: bytes <first>-<last>/<size>' with each chunk.",
                    "Content-Range", Map.of());
        }
        long first = Long.parseLong(m.group(1));
        long last = Long.parseLong(m.group(2));
        long total = Long.parseLong(m.group(3));
        if (total != size || first > last || last >= size) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "upload.invalid-range", "The range " + first + "-" + last
                    + "/" + total + " does not fit this upload of " + size + " bytes.", "Content-Range", Map.of());
        }
        return new long[] {first, last};
    }

    /** Copies at most {@code length + 1} bytes, so an over-long body is detected without reading it all. */
    private static long copy(InputStream in, FileChannel out, long position, long length) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int read;
        while (total <= length && (read = in.read(buffer, 0, (int) Math.min(buffer.length, length + 1 - total))) > 0) {
            int writable = (int) Math.min(read, length - total);
            if (writable > 0) {
                ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, writable);
                while (chunk.hasRemaining()) {
                    out.write(chunk, position + total + (writable - chunk.remaining()));
                }
            }
            total += read;
        }
        return total;
    }

    private static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException("cannot hash an upload", e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String newId() {
        StringBuilder id = new StringBuilder("u_");
        for (int i = 0; i < 22; i++) {
            id.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return id.toString();
    }

    private static String now() {
        return now(OffsetDateTime.now());
    }

    private static String now(OffsetDateTime at) {
        return at.truncatedTo(ChronoUnit.SECONDS).toString();
    }
}
