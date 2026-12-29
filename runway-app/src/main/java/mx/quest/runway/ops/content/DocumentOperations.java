package mx.quest.runway.ops.content;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.document.DocumentService;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.site.SiteStorageCeilings;
import mx.quest.runway.storage.IncomingFile;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.storage.SiteFileStore;
import mx.quest.runway.storage.UploadNames;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

/**
 * A site's documents: files offered for download under {@code /static/doc/}. What the site console's Documents screen
 * and the admin API's {@code /sites/{siteId}/documents} do. Every action needs {@code MANAGE_DOCUMENTS}, and every
 * change is written to the site's audit log.
 */
@Service
public class DocumentOperations {

    public static final String UPLOADED = "document.uploaded";
    public static final String DELETED = "document.deleted";
    public static final String DISABLED = "document.disabled";
    public static final String ENABLED = "document.enabled";

    private static final String ROOT = "static/doc/";

    private final OperationGuard guard;
    private final DocumentService documents;
    private final SiteFileStore store;
    private final SiteStorageCeilings ceilings;
    private final SiteLogService siteLog;

    public DocumentOperations(OperationGuard guard, DocumentService documents, SiteFileStore store,
                              SiteStorageCeilings ceilings, SiteLogService siteLog) {
        this.guard = guard;
        this.documents = documents;
        this.store = store;
        this.ceilings = ceilings;
        this.siteLog = siteLog;
    }

    /** One document. */
    @Schema(name = "SiteDocument", description = "One document of the site.")
    public record DocumentView(
            @Schema(description = "Its path inside `/static/doc/`; the calls name it by this. A file name, "
                    + "unless someone put the document in a sub-folder on the server.") String name,
            @Schema(description = "Its size in bytes.") long size,
            @Schema(description = "Whether it is withheld: visitors get 404 for it while the file is kept.")
            boolean disabled,
            @Schema(description = "Where it is served, from the site's root.") String url) {

        static DocumentView of(String name, long size, boolean disabled) {
            return new DocumentView(name, size, disabled,
                    "/" + ROOT + UriUtils.encodePath(name, StandardCharsets.UTF_8));
        }
    }

    /** Every document, by name. */
    public List<DocumentView> list(Caller caller, String siteId) {
        check(caller, siteId);
        return io(() -> documents.list(siteId).stream()
                .map(d -> DocumentView.of(d.path(), d.sizeBytes(), d.disabled())).toList());
    }

    /** One document's file, to be sent to the caller; a withheld one too. */
    public Path content(Caller caller, String siteId, String name) {
        check(caller, siteId);
        existing(siteId, name); // a name the list would give; anything else is no document
        return store.resolveServable(siteId, ROOT + name).orElseThrow(DocumentOperations::notFound);
    }

    /**
     * Stores a document; visitors can download it at once, unless one of that name was withheld, which stays so. A
     * document that is refused is not read, nor is any in a dry run.
     *
     * @param replace whether a document of that name may be overwritten
     */
    public DocumentView upload(Caller caller, String siteId, String name, IncomingFile file, boolean replace,
                               Mode mode) {
        check(caller, siteId);
        String stored;
        try {
            stored = UploadNames.safeLeaf(name);
        } catch (IllegalArgumentException e) {
            throw new OperationException(Kind.INVALID, "document.invalid-name", "That file name cannot be used. "
                    + "A name is more than dots and underscores, and has at most " + PathSafety.MAX_NAME_LENGTH
                    + " characters.",
                    "name", Map.of()).withConsoleMessage("op.documents.badName");
        }
        if (file.size() > documents.maxDocBytes()) {
            throw new OperationException(Kind.UNPROCESSABLE, "document.too-large", "A document may be at most "
                    + documents.maxDocBytes() + " bytes.").withConsoleMessage("op.documents.tooLarge");
        }
        try {
            store.requireWritable(siteId, ROOT + stored);
            if (store.isDirectory(siteId, ROOT + stored)) {
                throw new OperationException(Kind.CONFLICT, "document.is-folder",
                        "A folder already has that name.").withConsoleMessage("op.documents.badName");
            }
            long now = store.size(siteId, ROOT + stored);
            if (now >= 0 && !replace) {
                throw alreadyExists();
            }
            if (mode.applies()) {
                documents.add(siteId, name, file, replace);
                audit(caller, siteId, UPLOADED, stored);
            } else {
                ceilings.requireRoom(siteId, file.size(), now);
            }
        } catch (SiteStorageCeilings.OverCeiling e) {
            throw overLimit();
        } catch (FileAlreadyExistsException e) {
            throw alreadyExists(); // another upload of that name came first
        } catch (IllegalArgumentException e) {
            throw new OperationException(Kind.CONFLICT, "document.not-writable", "The documents folder goes through a "
                    + "symbolic link on the server, and Runway writes through none.")
                    .withConsoleMessage("op.documents.failed");
        } catch (IOException e) {
            throw new UncheckedIOException("the site's documents", e);
        }
        return DocumentView.of(stored, file.size(), documents.isDisabled(siteId, stored));
    }

    /** Withholds a document from visitors, or offers it again; the file is kept. */
    public DocumentView setDisabled(Caller caller, String siteId, String name, boolean disabled, Mode mode) {
        check(caller, siteId);
        DocumentView now = existing(siteId, name);
        // The service says whether it changed anything, so of two callers at once only one writes the audit line.
        if (mode.applies() && io(() -> documents.setDisabled(siteId, name, disabled))) {
            audit(caller, siteId, disabled ? DISABLED : ENABLED, name);
        }
        return DocumentView.of(name, now.size(), disabled);
    }

    /** Deletes a document; answers what it was. */
    public DocumentView delete(Caller caller, String siteId, String name, Mode mode) {
        check(caller, siteId);
        DocumentView was = existing(siteId, name);
        if (mode.applies()) {
            io(() -> documents.delete(siteId, name));
            audit(caller, siteId, DELETED, name);
        }
        return was;
    }

    /** Refuses a caller that may not manage documents, before a body is read. */
    public void check(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.MANAGE_DOCUMENTS);
    }

    /** The one document, without reading the folder, in which other calls may be writing. */
    private DocumentView existing(String siteId, String name) {
        long size = DocumentService.isDocumentPath(name) ? store.size(siteId, ROOT + name) : -1;
        if (size < 0) {
            throw notFound();
        }
        return DocumentView.of(name, size, documents.isDisabled(siteId, name));
    }

    private interface Action<T> {
        T run() throws IOException;
    }

    private static <T> T io(Action<T> action) {
        try {
            return action.run();
        } catch (IOException e) {
            throw new UncheckedIOException("the site's documents", e);
        }
    }

    private static OperationException notFound() {
        return new OperationException(Kind.NOT_FOUND, "document.not-found", "The site has no document with that name.")
                .withConsoleMessage("op.documents.gone");
    }

    private static OperationException alreadyExists() {
        return new OperationException(Kind.CONFLICT, "document.already-exists",
                "The site has a document with that name. Send `replace: true` to overwrite it.");
    }

    private static OperationException overLimit() {
        return new OperationException(Kind.CONFLICT, "document.over-storage-limit", "The site's files would go over "
                + "their storage limit. Delete some, or ask the platform's operator to raise it.")
                .withConsoleMessage("op.documents.overCeiling");
    }

    private void audit(Caller caller, String siteId, String action, String name) {
        siteLog.auditNow(siteId, caller.auditActor(), action, caller.withAuditDetail(name));
    }
}
