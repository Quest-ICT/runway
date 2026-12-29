package mx.quest.runway.ops.content;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.console.SiteConfigInput;
import mx.quest.runway.icon.IconGenerationService;
import mx.quest.runway.icon.IconRasterizer.IconRenderException;
import mx.quest.runway.icon.SiteIcon;
import mx.quest.runway.icon.SiteIconService;
import mx.quest.runway.icon.SiteManifest;
import mx.quest.runway.icon.SiteManifestService;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.storage.IncomingFile;
import org.springframework.stereotype.Service;

/**
 * A site's icons and its web app manifest: what the site console's Icons and Manifest screens and the admin API's
 * {@code /sites/{siteId}/icons} and {@code /sites/{siteId}/manifest} do. Every change needs {@code CONFIGURE_SITE};
 * {@code READ_SITE_SETTINGS} is enough to read;
 * and every change is written to the site's audit log.
 */
@Service
public class IconOperations {

    public static final String UPLOADED = "icon.uploaded";
    public static final String GENERATED = "icon.generated";
    public static final String DELETED = "icon.deleted";
    public static final String MANIFEST_CHANGED = "manifest.changed";

    private final OperationGuard guard;
    private final SiteIconService icons;
    private final IconGenerationService generation;
    private final SiteManifestService manifests;
    private final SiteLogService siteLog;

    public IconOperations(OperationGuard guard, SiteIconService icons, IconGenerationService generation,
                          SiteManifestService manifests, SiteLogService siteLog) {
        this.guard = guard;
        this.icons = icons;
        this.generation = generation;
        this.manifests = manifests;
        this.siteLog = siteLog;
    }

    /** One of the icons a site can have. */
    @Schema(name = "SiteIconSlot", description = "One of the icons a site can have.")
    public record IconView(
            @Schema(description = "`svg-favicon`, `favicon-ico`, `apple-touch`, `icon-192` or `icon-512`.") String slot,
            @Schema(description = "The media type it is served as.") String contentType,
            @Schema(description = "Where it is served, from the site's root.") String url,
            @Schema(description = "Whether the site has one.") boolean present) {
    }

    /** A change to the manifest; an unset field keeps its value, {@code null} or blank clears it. */
    public record ManifestEdit(Patch<String> name, Patch<String> shortName, Patch<String> description,
                               Patch<String> themeColor, Patch<String> backgroundColor, Patch<String> display,
                               Patch<String> lang) {
    }

    /** Every slot, whether filled or not. */
    public List<IconView> list(Caller caller, String siteId) {
        read(caller, siteId);
        Set<SiteIcon> present = icons.presentSlots(siteId);
        return Arrays.stream(SiteIcon.values()).map(i -> view(i, present.contains(i))).toList();
    }

    /** The slot's image and its media type. */
    public byte[] content(Caller caller, String siteId, String slot) {
        read(caller, siteId);
        return icons.read(siteId, icon(slot)).orElseThrow(IconOperations::notFound);
    }

    /** The slot as {@link #list} shows it. */
    public IconView get(Caller caller, String siteId, String slot) {
        read(caller, siteId);
        return view(icon(slot), icons.present(siteId, icon(slot)));
    }

    /** Puts an image in a slot, replacing the one there. The image is stored as it is, not checked or resized. */
    public IconView store(Caller caller, String siteId, String slot, byte[] image, Mode mode) {
        check(caller, siteId);
        SiteIcon icon = icon(slot);
        requireSize(image.length);
        requireWritable(siteId, icon);
        if (mode.applies()) {
            io(() -> {
                icons.store(siteId, icon, image);
                return null;
            });
            audit(caller, siteId, UPLOADED, icon.key());
        }
        return view(icon, true);
    }

    /**
     * Makes every icon from one SVG image, replacing those there. Every icon is drawn and checked before the first one
     * is replaced; the image is read only when it is no larger than an icon may be.
     *
     * @throws OperationException {@code icon.invalid-svg} when it is not an SVG image that can be drawn,
     *                            {@code icon.too-large} when it, or an icon drawn from it, is over the limit
     */
    public List<IconView> generate(Caller caller, String siteId, IncomingFile svg, Mode mode) {
        check(caller, siteId);
        requireSize(svg.size());
        try {
            Map<SiteIcon, byte[]> drawn = generation.render(svg.readAll());
            drawn.forEach((icon, image) -> {
                if (image.length > icons.maxBytes()) {
                    throw new OperationException(Kind.UNPROCESSABLE, "icon.too-large", "The " + icon.key()
                            + " icon drawn from this image has " + image.length + " bytes, and an icon may have at "
                            + "most " + icons.maxBytes() + ". Nothing was changed. Simplify the image.")
                            .withConsoleMessage("op.icons.drawnTooLarge", icon.key());
                }
                requireWritable(siteId, icon);
            });
            if (mode.applies()) {
                generation.store(siteId, drawn);
                audit(caller, siteId, GENERATED, drawn.size() + " icons");
                return list(caller, siteId);
            }
            return drawn.keySet().stream().map(i -> view(i, true)).toList();
        } catch (IconRenderException e) {
            throw new OperationException(Kind.UNPROCESSABLE, "icon.invalid-svg", "That is not an SVG image that can "
                    + "be drawn. Nothing was changed.").withConsoleMessage("op.icons.badSvg");
        } catch (IOException e) {
            throw new UncheckedIOException("the site's icons", e);
        }
    }

    /** Empties a slot. */
    public IconView delete(Caller caller, String siteId, String slot, Mode mode) {
        check(caller, siteId);
        SiteIcon icon = icon(slot);
        if (!icons.present(siteId, icon)) {
            throw notFound();
        }
        if (mode.applies()) {
            io(() -> icons.remove(siteId, icon));
            audit(caller, siteId, DELETED, icon.key());
        }
        return view(icon, false);
    }

    /** The manifest's fields; {@code null} where the site has set none. */
    public SiteManifest manifest(Caller caller, String siteId) {
        read(caller, siteId);
        return manifests.get(siteId);
    }

    /**
     * Changes the manifest.
     *
     * @throws OperationException {@code manifest.invalid} naming the field
     */
    public SiteManifest editManifest(Caller caller, String siteId, ManifestEdit change, Mode mode) {
        check(caller, siteId);
        // Merged from the manifest as it is stored at that moment, so two changes at once both hold.
        UnaryOperator<SiteManifest> merge = now -> new SiteManifest(text(change.name(), now.name()),
                text(change.shortName(), now.shortName()), text(change.description(), now.description()),
                rule("themeColor", change.themeColor(), now.themeColor(), HeadFieldRules::colour),
                rule("backgroundColor", change.backgroundColor(), now.backgroundColor(), HeadFieldRules::colour),
                rule("display", change.display(), now.display(), HeadFieldRules::display),
                rule("lang", change.lang(), now.lang(), HeadFieldRules::language));
        if (!mode.applies()) {
            return merge.apply(manifests.get(siteId));
        }
        var done = io(() -> manifests.update(siteId, merge));
        if (done.written()) {
            audit(caller, siteId, MANIFEST_CHANGED, "");
        }
        return done.after();
    }

    /** Refuses a caller that may not configure the site, before a body is read. */
    public void check(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE);
    }

    private void read(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE, Permissions.READ_SITE_SETTINGS);
    }

    // --- internals ----------------------------------------------------------------------------------

    static String text(Patch<String> change, String current) {
        String value = change.or(current);
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** Checks a value only when it is being changed, so an old value never blocks a change of another field. */
    static String rule(String prefix, String field, Patch<String> change, String current,
                       UnaryOperator<String> rule) {
        if (!change.set()) {
            return current;
        }
        try {
            return rule.apply(change.value());
        } catch (SiteConfigInput.Invalid e) {
            throw new OperationException(Kind.INVALID, prefix + ".invalid", e.getMessage(), field, Map.of())
                    .withConsoleMessage(e.messageKey());
        }
    }

    private static String rule(String field, Patch<String> change, String current, UnaryOperator<String> rule) {
        return rule("manifest", field, change, current, rule);
    }

    private static IconView view(SiteIcon icon, boolean present) {
        return new IconView(icon.key(), icon.contentType(), icon.url(), present);
    }

    private static SiteIcon icon(String slot) {
        return SiteIcon.fromKey(slot).orElseThrow(() -> new OperationException(Kind.NOT_FOUND, "icon.unknown-slot",
                "The slots are " + String.join(", ", Arrays.stream(SiteIcon.values()).map(SiteIcon::key).toList())
                        + ".").withConsoleMessage("op.icons.unknownSlot"));
    }

    /** Refuses a place that {@link SiteIconService} would not write to, in a dry run as in the real call. */
    private void requireWritable(String siteId, SiteIcon icon) {
        try {
            icons.requireWritable(siteId, icon);
        } catch (IllegalArgumentException link) {
            throw new OperationException(Kind.CONFLICT, "icon.not-writable", "The site's icons folder goes through a "
                    + "symbolic link on the server, and Runway writes through none.")
                    .withConsoleMessage("op.icons.failed");
        }
    }

    private void requireSize(long size) {
        if (size == 0) {
            throw new OperationException(Kind.INVALID, "icon.empty", "Send the image.")
                    .withConsoleMessage("op.icons.noFile");
        }
        if (size > icons.maxBytes()) {
            throw new OperationException(Kind.UNPROCESSABLE, "icon.too-large", "An icon may be at most "
                    + icons.maxBytes() + " bytes.").withConsoleMessage("op.icons.tooLarge");
        }
    }

    private static OperationException notFound() {
        return new OperationException(Kind.NOT_FOUND, "icon.not-found", "The site has no icon in that slot.");
    }

    private interface Action<T> {
        T run() throws IOException;
    }

    private static <T> T io(Action<T> action) {
        try {
            return action.run();
        } catch (IOException e) {
            throw new UncheckedIOException("the site's icons", e);
        }
    }

    private void audit(Caller caller, String siteId, String action, String detail) {
        siteLog.auditNow(siteId, caller.auditActor(), action, caller.withAuditDetail(detail));
    }
}
