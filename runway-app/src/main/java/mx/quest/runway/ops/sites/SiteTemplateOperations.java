package mx.quest.runway.ops.sites;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.sites.SiteOperations.Patch;
import mx.quest.runway.site.SeedTemplateStore;
import org.springframework.stereotype.Service;

/**
 * Site templates: the named catalog of starting points a new site is born from,
 * and the files inside each. Shared by the console's Site templates screen and the admin API. Every call needs
 * {@code MANAGE_STYLES}. A change affects sites created afterwards only: an existing site owns its copy.
 *
 * <p>The built-in {@code default} template always exists; it cannot be deleted or renamed, but its files can be
 * edited and reset like any other's. Each change writes an activity-log line, file saves and resets included (the
 * console wrote none for those before).
 */
@Service
public class SiteTemplateOperations {

    private final OperationGuard guard;
    private final SeedTemplateStore catalog;
    private final AppActivityLog activity;

    public SiteTemplateOperations(OperationGuard guard, SeedTemplateStore catalog, AppActivityLog activity) {
        this.guard = guard;
        this.catalog = catalog;
        this.activity = activity;
    }

    /**
     * A site template.
     *
     * @param id          its id
     * @param name        its display name
     * @param description what it is for
     * @param builtIn     it is the built-in {@code default}
     * @param files       its files, or {@code null} in a list
     */
    public record TemplateView(
            @Schema(description = "Its id.") String id,
            @Schema(description = "Its display name.") String name,
            @Schema(description = "What it is for.") String description,
            @Schema(description = "It is the built-in `default`.") boolean builtIn,
            @Schema(description = "Its files, or `null` in a list.") List<FileView> files) {
    }

    /**
     * A file of a site template.
     *
     * @param name       the file name
     * @param overridden it differs from the platform default
     */
    public record FileView(
            @Schema(description = "The file name.") String name,
            @Schema(description = "It differs from the platform default.") boolean overridden) {
    }

    /** Every template. */
    public List<TemplateView> list(Caller caller) {
        require(caller);
        return catalog.templates().stream().map(t -> new TemplateView(t.id(), t.name(), t.description(),
                t.builtIn(), null)).toList();
    }

    /** One template with its files. */
    public TemplateView get(Caller caller, String id) {
        require(caller);
        return view(existing(id));
    }

    /** Creates a template, copying {@code copyFrom}'s files (the default's when {@code null}). */
    public TemplateView create(Caller caller, String id, String name, String description, String copyFrom,
                               Mode mode) {
        require(caller);
        String templateId = id == null ? "" : id.trim();
        if (!mode.applies()) {
            precheckNew(templateId);
            if (copyFrom != null && !copyFrom.isBlank() && !catalog.templateExists(copyFrom.trim())) {
                throw coded(new SeedTemplateStore.Invalid("noSource", "no such template to copy: " + copyFrom,
                        copyFrom));
            }
            return new TemplateView(templateId, name, description, false, null);
        }
        stored(() -> {
            catalog.createTemplate(templateId, name, description, copyFrom);
            return null;
        });
        activity.record(caller.auditActor(), "site-template.created", caller.withAuditDetail(templateId));
        return view(templateId);
    }

    /** Creates a template from an exported archive's bytes. */
    public TemplateView importZip(Caller caller, String id, String name, String description, byte[] zip, Mode mode) {
        require(caller);
        String templateId = id == null ? "" : id.trim();
        if (!mode.applies()) {
            precheckNew(templateId);
            return new TemplateView(templateId, name, description, false, null);
        }
        stored(() -> catalog.importZip(templateId, name, description, zip));
        activity.record(caller.auditActor(), "site-template.imported", caller.withAuditDetail(templateId));
        return view(templateId);
    }

    /** Changes a template's name and description; an unset field keeps. The id never changes. */
    public TemplateView updateDetails(Caller caller, String id, Patch<String> name, Patch<String> description,
                                      Mode mode) {
        require(caller);
        SeedTemplateStore.SiteTemplate current = existing(id);
        String newName = name.set() ? name.value() : current.name();
        String newDescription = description.set() ? description.value() : current.description();
        if (mode.applies()) {
            stored(() -> {
                catalog.updateDetails(current.id(), newName, newDescription);
                return null;
            });
            activity.record(caller.auditActor(), "site-template.renamed", caller.withAuditDetail(current.id()));
            return view(current.id());
        }
        if (current.builtIn() && name.set()) {
            throw coded(new SeedTemplateStore.Invalid("defaultNameFixed", "the default template keeps its name",
                    current.id()));
        }
        return new TemplateView(current.id(), newName, newDescription, current.builtIn(), null);
    }

    /** Deletes a template; sites born from it keep their files. The {@code default} cannot be deleted. */
    public TemplateView delete(Caller caller, String id, Mode mode) {
        require(caller);
        TemplateView before = view(existing(id));
        if (before.builtIn()) {
            throw coded(new SeedTemplateStore.Invalid("defaultUndeletable", "the default template cannot be deleted",
                    before.id()));
        }
        if (mode.applies()) {
            stored(() -> {
                catalog.deleteTemplate(before.id());
                return null;
            });
            activity.record(caller.auditActor(), "site-template.deleted", caller.withAuditDetail(before.id()));
        }
        return before;
    }

    /** A template as an archive another server can import. */
    public byte[] exportZip(Caller caller, String id) {
        require(caller);
        return stored(() -> catalog.exportZip(existing(id).id()));
    }

    /** One file's text, the template's own or the platform default when it has none. */
    public String readFile(Caller caller, String id, String file) {
        require(caller);
        String templateId = existing(id).id();
        requireSeedFile(file);
        return catalog.readText(templateId, file);
    }

    /** Replaces one file's text. */
    public FileView saveFile(Caller caller, String id, String file, String content, Mode mode) {
        require(caller);
        String templateId = existing(id).id();
        requireSeedFile(file);
        if (mode.applies()) {
            stored(() -> {
                catalog.save(templateId, file, content == null ? "" : content);
                return null;
            });
            activity.record(caller.auditActor(), "site-template.file-saved",
                    caller.withAuditDetail(templateId + "/" + file));
        }
        return new FileView(file, true);
    }

    /**
     * Resets one file to the platform default.
     *
     * @return the file after the reset; {@code overridden} is then {@code false}
     */
    public FileView resetFile(Caller caller, String id, String file, Mode mode) {
        require(caller);
        String templateId = existing(id).id();
        requireSeedFile(file);
        if (mode.applies() && Boolean.TRUE.equals(stored(() -> catalog.reset(templateId, file)))) {
            activity.record(caller.auditActor(), "site-template.file-reset",
                    caller.withAuditDetail(templateId + "/" + file));
        }
        return new FileView(file, false);
    }

    /**
     * Resets every file of a template to the platform default.
     *
     * @return how many files were reset (in a dry run: would be)
     */
    public int resetAll(Caller caller, String id, Mode mode) {
        require(caller);
        String templateId = existing(id).id();
        if (!mode.applies()) {
            return (int) catalog.files(templateId).stream().filter(SeedTemplateStore.SeedTemplateView::overridden)
                    .count();
        }
        int removed = catalog.resetAll(templateId);
        if (removed > 0) {
            activity.record(caller.auditActor(), "site-template.reset", caller.withAuditDetail(templateId + " ("
                    + removed + " files)"));
        }
        return removed;
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private void require(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_STYLES);
    }

    private SeedTemplateStore.SiteTemplate existing(String id) {
        if (id == null || !catalog.templateExists(id)) {
            throw coded(new SeedTemplateStore.Invalid("noSuchTemplate", "no such template: " + id,
                    id == null ? "" : id));
        }
        return catalog.template(id);
    }

    private TemplateView view(String id) {
        return view(catalog.template(id));
    }

    private TemplateView view(SeedTemplateStore.SiteTemplate t) {
        return new TemplateView(t.id(), t.name(), t.description(), t.builtIn(), catalog.files(t.id()).stream()
                .map(f -> new FileView(f.name(), f.overridden())).toList());
    }

    private void requireSeedFile(String file) {
        if (file == null || !catalog.isSeedFile(file)) {
            throw coded(new SeedTemplateStore.Invalid("notSeedFile", "not a site template file: " + file,
                    file == null ? "" : file));
        }
    }

    private void precheckNew(String templateId) {
        if (!mx.quest.runway.storage.PathSafety.isSafeId(templateId)) {
            throw invalidId();
        }
        if (catalog.templateExists(templateId)) {
            throw coded(new SeedTemplateStore.Invalid("exists", "template already exists: " + templateId,
                    templateId));
        }
    }

    private static OperationException invalidId() {
        return new OperationException(Kind.INVALID, "site-template.invalid-id", "A template id is lowercase letters, "
                + "digits and '-', starting with a letter or digit.", "id", Map.of());
    }

    /** Runs a catalog call, turning its coded refusals into operation refusals. */
    private <T> T stored(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (SeedTemplateStore.Invalid invalid) {
            throw coded(invalid);
        } catch (IllegalArgumentException unsafe) {   // PathSafety: the only unsafe input left is the id
            throw invalidId();
        }
    }

    /** A catalog refusal as an operation refusal: a stable code, and the console's own message for it. */
    static OperationException coded(SeedTemplateStore.Invalid invalid) {
        String code = invalid.code();
        Kind kind = switch (code) {
            case "noSuchTemplate", "notSeedFile" -> Kind.NOT_FOUND;
            case "exists", "reservedId", "defaultUndeletable", "defaultNameFixed" -> Kind.CONFLICT;
            case "noSource", "badArchive", "missingFiles" -> Kind.UNPROCESSABLE;
            default -> Kind.INVALID;
        };
        String apiCode = switch (code) {
            case "noSuchTemplate" -> "site-template.not-found";
            case "notSeedFile" -> "site-template.no-such-file";
            default -> "site-template." + code.replaceAll("([a-z])([A-Z])", "$1-$2").toLowerCase(java.util.Locale.ROOT);
        };
        String field = switch (code) {
            case "nameTooLong", "defaultNameFixed" -> "name";
            case "descriptionTooLong" -> "description";
            case "noSource" -> "copyFrom";
            case "exists", "reservedId" -> "id";
            default -> null;
        };
        return new OperationException(kind, apiCode, sentence(invalid.getMessage()), field, Map.of())
                .withConsoleMessage("op.sitetpl.error." + code, invalid.args());
    }

    private static String sentence(String message) {
        if (message == null || message.isEmpty()) {
            return "The site template refused the change.";
        }
        String first = Character.toUpperCase(message.charAt(0)) + message.substring(1);
        return first.endsWith(".") ? first : first + ".";
    }
}
