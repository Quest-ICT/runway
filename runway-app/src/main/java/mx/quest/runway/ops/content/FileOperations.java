package mx.quest.runway.ops.content;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.site.SiteStorageCeilings;
import mx.quest.runway.site.StaticFilesService;
import mx.quest.runway.site.StaticFilesService.Refused;
import mx.quest.runway.storage.IncomingFile;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.storage.SiteFileStore;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

/**
 * A site's static files: the styles, scripts, images and other files its pages load from {@code /static/}. What the
 * site console's Static files screen and the admin API's {@code /sites/{siteId}/files} do. Every action needs
 * {@code CONFIGURE_SITE}, and every change is written to the site's audit log. The {@code doc} folder belongs to
 * {@link DocumentOperations} and is refused here.
 */
@Service
public class FileOperations {

    public static final String UPLOADED = "static.uploaded";
    public static final String FOLDER_CREATED = "static.folder-created";
    public static final String DELETED = "static.deleted";

    private final OperationGuard guard;
    private final StaticFilesService files;
    private final SiteFileStore store;
    private final SiteStorageCeilings ceilings;
    private final SiteLogService siteLog;

    public FileOperations(OperationGuard guard, StaticFilesService files, SiteFileStore store,
                          SiteStorageCeilings ceilings, SiteLogService siteLog) {
        this.guard = guard;
        this.files = files;
        this.store = store;
        this.ceilings = ceilings;
        this.siteLog = siteLog;
    }

    /** One file or folder. */
    @Schema(name = "SiteFile", description = "One file or folder of the site.")
    public record FileEntry(
            @Schema(description = "Its path inside the site's static folder; the calls name it by this.") String path,
            @Schema(description = "`file` or `folder`.") String kind,
            @Schema(description = "The file's size in bytes; 0 for a folder.") long size,
            @Schema(description = "When it last changed.") Instant modified,
            @Schema(description = "Where a file is served, from the site's root; `null` for a folder.",
                    nullable = true) String url) {

        static FileEntry of(String path, SiteFileStore.Entry entry) {
            return new FileEntry(path, entry.directory() ? "folder" : "file", entry.size(),
                    Instant.ofEpochMilli(entry.modified()), entry.directory() ? null
                    : "/static/" + UriUtils.encodePath(path, StandardCharsets.UTF_8));
        }
    }

    /** What the site's files use, and what they may. */
    @Schema(name = "SiteStorage", description = "What the site's files use, and what they may.")
    public record Storage(
            @Schema(description = "Bytes the site's static files and documents use now.") long usedBytes,
            @Schema(description = "The most they may use, set by the platform; `null` for no limit.",
                    nullable = true) Long ceilingBytes,
            @Schema(description = "The largest single file accepted, in bytes.") long maxFileBytes,
            @Schema(description = "The file name extensions accepted.") List<String> extensions) {
    }

    /** The contents of one folder: folders first, each kind by name. Blank is the static folder itself. */
    public List<FileEntry> list(Caller caller, String siteId, String folder) {
        check(caller, siteId);
        return run(() -> {
            String dir = StaticFilesService.existingPath(folder);
            if (!files.folderExists(siteId, dir)) {
                throw notFound();
            }
            return files.list(siteId, dir).stream().map(e -> FileEntry.of(join(dir, e.name()), e)).toList();
        });
    }

    /** What the site's files use, and the limits an upload meets. */
    public Storage storage(Caller caller, String siteId) {
        check(caller, siteId);
        SiteStorageCeilings.Ceiling ceiling = ceilings.of(siteId);
        return new Storage(ceilings.usedBytes(siteId), ceiling.limited() ? ceiling.bytes() : null,
                files.maxFileBytes(), StaticFilesService.ALLOWED_EXTENSIONS.stream().sorted().toList());
    }

    /** One file, to be sent to the caller. */
    public Path content(Caller caller, String siteId, String path) {
        check(caller, siteId);
        return run(() -> {
            String rel = StaticFilesService.existingPath(path);
            requireNotDocuments(rel);
            return store.resolveServable(siteId, under(rel)).orElseThrow(FileOperations::notFound);
        });
    }

    /**
     * Stores a file. Visitors can load it at once. A file that is refused is not read, nor is any in a dry run.
     *
     * @param folder  the folder, created when it does not exist; spaces around a new one's name are dropped
     * @param name    the file's name; characters that do not belong in an address are replaced
     * @param replace whether a file of that name may be overwritten
     */
    public FileEntry upload(Caller caller, String siteId, String folder, String name, IncomingFile file,
                            boolean replace, Mode mode) {
        check(caller, siteId);
        return run(() -> {
            String path;
            if (mode.applies()) {
                path = files.upload(siteId, folder, name, file, replace);
                audit(caller, siteId, UPLOADED, path);
            } else {
                path = files.checkUpload(siteId, folder, name, file.size(), replace);
            }
            return FileEntry.of(path, (mode.applies() ? store.entry(siteId, under(path))
                    : Optional.<SiteFileStore.Entry>empty()).orElseGet(() -> new SiteFileStore.Entry(path, false,
                    file.size(), System.currentTimeMillis())));
        });
    }

    /** Creates a folder inside {@code folder}; one that exists is left as it is, and nothing is written to the log. */
    public FileEntry createFolder(Caller caller, String siteId, String folder, String name) {
        check(caller, siteId);
        return run(() -> {
            StaticFilesService.Folder made = files.createFolder(siteId, folder, name);
            if (made.created()) {
                audit(caller, siteId, FOLDER_CREATED, made.path());
            }
            return entry(siteId, made.path());
        });
    }

    /** Deletes a file, or a folder when it is empty; answers what it was. */
    public FileEntry delete(Caller caller, String siteId, String path, Mode mode) {
        check(caller, siteId);
        return run(() -> {
            String rel = StaticFilesService.existingPath(path);
            if (rel.isEmpty()) {
                throw new Refused("badPath", "");
            }
            requireNotDocuments(rel);
            FileEntry was = entry(siteId, rel);
            if ("folder".equals(was.kind()) && !files.list(siteId, rel).isEmpty()) {
                throw notEmpty();
            }
            if (mode.applies()) {
                if (!files.delete(siteId, rel)) {
                    // Something arrived in the folder, or the entry went away, since it was looked at.
                    throw "folder".equals(was.kind()) ? notEmpty() : notFound();
                }
                ceilings.changed(siteId);
                audit(caller, siteId, DELETED, rel);
            }
            return was;
        });
    }

    /** Refuses a caller that may not manage the site's files, before a body is read. */
    public void check(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE);
    }

    // --- internals ----------------------------------------------------------------------------------

    private FileEntry entry(String siteId, String rel) {
        return store.entry(siteId, under(rel)).map(e -> FileEntry.of(rel, e)).orElseThrow(FileOperations::notFound);
    }

    private interface Action<T> {
        T run() throws IOException;
    }

    private static <T> T run(Action<T> action) {
        try {
            return action.run();
        } catch (Refused why) {
            throw refusal(why);
        } catch (IOException e) {
            throw new UncheckedIOException("the site's static files", e);
        }
    }

    private static void requireNotDocuments(String rel) {
        if (StaticFilesService.isDocuments(rel)) {
            throw new Refused("documents", "");
        }
    }

    private static OperationException notFound() {
        return new OperationException(Kind.NOT_FOUND, "file.not-found", "The site has no such file or folder.")
                .withConsoleMessage("op.static.notDeleted");
    }

    private static OperationException notEmpty() {
        return new OperationException(Kind.CONFLICT, "file.folder-not-empty",
                "The folder is not empty. Delete what it holds first.").withConsoleMessage("op.static.notDeleted");
    }

    private static OperationException refusal(Refused why) {
        return (switch (why.code()) {
            case "exists" -> new OperationException(Kind.CONFLICT, "file.already-exists",
                    "Something with that name exists there. Send `replace: true` to overwrite a file.");
            case "isFolder" -> new OperationException(Kind.CONFLICT, "file.is-folder",
                    "A folder already has that name.");
            case "overCeiling" -> new OperationException(Kind.CONFLICT, "file.over-storage-limit",
                    "The site's files would go over their storage limit. Delete some, or ask the platform's operator "
                            + "to raise it.");
            case "notWritable" -> new OperationException(Kind.CONFLICT, "file.not-writable",
                    "That place goes through a symbolic link on the server, and Runway writes through none.");
            case "documents" -> new OperationException(Kind.CONFLICT, "file.documents-folder",
                    "The `doc` folder holds the site's documents; use the documents calls.");
            case "badType" -> new OperationException(Kind.UNPROCESSABLE, "file.type-not-allowed",
                    "Files of that type cannot be stored here. The storage call lists the extensions accepted.",
                    "name", Map.of());
            case "tooLarge" -> new OperationException(Kind.UNPROCESSABLE, "file.too-large",
                    "The file is over the largest size accepted; the storage call gives it.");
            case "tooDeep" -> new OperationException(Kind.INVALID, "file.too-deep", "Folders nest at most 8 deep.",
                    "folder", Map.of());
            case "badFolder" -> new OperationException(Kind.INVALID, "file.invalid-folder-name",
                    "A folder's name is 1 to 64 letters, digits, `.`, `_` or `-`, and does not start with a dot.",
                    "name", Map.of());
            case "badPath" -> new OperationException(Kind.INVALID, "file.invalid-path",
                    "That is not a path inside the site's static folder.", "path", Map.of());
            default -> new OperationException(Kind.INVALID, "file.invalid-name", "That file name cannot be used. A "
                    + "name does not start with a dot, is more than underscores, and has at most "
                    + PathSafety.MAX_NAME_LENGTH + " characters.", "name", Map.of());
        }).withConsoleMessage("op.static.refused." + why.code());
    }

    private void audit(Caller caller, String siteId, String action, String path) {
        siteLog.auditNow(siteId, caller.auditActor(), action, caller.withAuditDetail(path));
    }

    private static String under(String rel) {
        return StaticFilesService.ROOT + "/" + rel;
    }

    private static String join(String dir, String name) {
        return dir.isEmpty() ? name : dir + "/" + name;
    }
}
