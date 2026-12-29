package mx.quest.runway.console;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import mx.quest.runway.icon.IconGenerationService;
import mx.quest.runway.icon.SiteIcon;
import mx.quest.runway.icon.SiteIconService;
import mx.quest.runway.icon.SiteManifestService;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.content.IconOperations.ManifestEdit;
import mx.quest.runway.ops.content.IconOperations;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.storage.IncomingFile;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The tenant console's icon &amp; manifest screens. {@code /__admin/icons} uploads/removes the fixed icon slots
 * (favicons, apple-touch, PWA icons); {@code /__admin/manifest} edits the Web App Manifest fields — two separate
 * menu entries over the same site config. A manager can upload each slot manually, or <b>generate the whole
 * raster set (apple-touch / 192 / 512 PNG + favicon.ico) plus the SVG favicon from one uploaded SVG</b> (see
 * {@link IconGenerationService}). Both screens gated by {@code CONFIGURE_SITE}; a slot is always resolved through
 * the closed {@link SiteIcon} enum, so no request ever names a file on disk.
 */
@Controller
public class IconsController {

    private final SiteResolver siteResolver;
    private final SiteIconService icons;
    private final SiteManifestService manifests;
    private final IconOperations operations;
    private final MessageSource messages;

    public IconsController(SiteResolver siteResolver, SiteIconService icons, SiteManifestService manifests,
                           IconOperations operations,
                           @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.siteResolver = siteResolver;
        this.icons = icons;
        this.manifests = manifests;
        this.operations = operations;
        this.messages = messages;
    }

    /** A slot's state for the screen: its stable key, public URL, and whether the site has provided it. */
    public record IconSlotView(String key, String url, boolean present) {
    }

    @GetMapping("/__admin/icons")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String page(Model model) {
        String siteId = currentSiteId();
        Set<SiteIcon> present = icons.presentSlots(siteId);
        List<IconSlotView> slots = Arrays.stream(SiteIcon.values())
                .map(icon -> new IconSlotView(icon.key(), icon.url(), present.contains(icon)))
                .toList();
        model.addAttribute("slots", slots);
        model.addAttribute("maxSize", mx.quest.runway.web.UploadLimits.describe(icons.maxBytes()));
        model.addAttribute("cb", System.currentTimeMillis()); // preview cache-buster so a re-upload shows at once
        model.addAttribute("contentTemplate", "operator/admin/icons");
        model.addAttribute("pageTitleKey", "op.icons.title");
        return "operator/op-layout";
    }

    @GetMapping("/__admin/manifest")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String manifestPage(Model model) {
        model.addAttribute("manifest", manifests.get(currentSiteId()));
        model.addAttribute("contentTemplate", "operator/admin/web-manifest");
        model.addAttribute("pageTitleKey", "op.manifest.title");
        return "operator/op-layout";
    }

    @PostMapping("/__admin/icons/{slot}/upload")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String upload(@PathVariable String slot, @RequestParam("file") MultipartFile file,
                         Authentication authentication, RedirectAttributes redirect) {
        String siteId = currentSiteId();
        return run(redirect, "redirect:/__admin/icons", () -> {
            operations.store(ConsoleCallers.person(authentication, siteId), siteId, slot, bytes(file), Mode.APPLY);
            return message("op.icons.uploaded", "Icon updated.");
        });
    }

    @PostMapping("/__admin/icons/generate")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String generate(@RequestParam("svg") MultipartFile svg, Authentication authentication,
                           RedirectAttributes redirect) {
        String siteId = currentSiteId();
        return run(redirect, "redirect:/__admin/icons", () -> {
            int made = operations.generate(ConsoleCallers.person(authentication, siteId), siteId, incoming(svg),
                    Mode.APPLY).size();
            return messages.getMessage("op.icons.generated", new Object[] {made},
                    "Generated " + made + " icons from the SVG.", LocaleContextHolder.getLocale());
        });
    }

    @PostMapping("/__admin/icons/{slot}/delete")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String delete(@PathVariable String slot, Authentication authentication, RedirectAttributes redirect) {
        String siteId = currentSiteId();
        return run(redirect, "redirect:/__admin/icons", () -> {
            try {
                operations.delete(ConsoleCallers.person(authentication, siteId), siteId, slot, Mode.APPLY);
            } catch (OperationException refused) {
                if (!"icon.not-found".equals(refused.code())) {
                    throw refused; // an icon already gone is what the click asked for
                }
            }
            return message("op.icons.removed", "Icon removed.");
        });
    }

    @PostMapping("/__admin/manifest")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String saveManifest(@RequestParam(required = false) String name,
                               @RequestParam(required = false) String shortName,
                               @RequestParam(required = false) String description,
                               @RequestParam(required = false) String themeColor,
                               @RequestParam(required = false) String backgroundColor,
                               @RequestParam(required = false) String display,
                               @RequestParam(required = false) String lang,
                               Authentication authentication, RedirectAttributes redirect) {
        String siteId = currentSiteId();
        return run(redirect, "redirect:/__admin/manifest", () -> {
            operations.editManifest(ConsoleCallers.person(authentication, siteId), siteId,
                    new ManifestEdit(Patch.of(name), Patch.of(shortName), Patch.of(description), Patch.of(themeColor),
                            Patch.of(backgroundColor), Patch.of(display), Patch.of(lang)), Mode.APPLY);
            return message("op.icons.manifestSaved", "Manifest saved.");
        });
    }

    private interface Action {
        String run() throws IOException;
    }

    /** Runs {@code action} and shows its answer; a refusal or a failure becomes the error flash. */
    private String run(RedirectAttributes redirect, String back, Action action) {
        try {
            redirect.addFlashAttribute("flash", action.run());
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (IOException | UncheckedIOException e) {
            redirect.addFlashAttribute("error", message("op.icons.failed", "Could not save the icon."));
        }
        return back;
    }

    /** The uploaded file, unread; an empty one for no file. */
    private static IncomingFile incoming(MultipartFile file) {
        return file == null ? IncomingFile.of(new byte[0]) : IncomingFile.of(file.getSize(), file::getInputStream);
    }

    /** The uploaded bytes; none for no file, and no more than one over the limit, which is refused all the same. */
    private byte[] bytes(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            return new byte[0];
        }
        try (java.io.InputStream in = file.getInputStream()) {
            return in.readNBytes(Math.toIntExact(Math.min(Integer.MAX_VALUE - 8L, icons.maxBytes() + 1)));
        }
    }

    private String currentSiteId() {
        return siteResolver.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no bound tenancy"))
                .id();
    }

    private String message(String key, String fallback) {
        return messages.getMessage(key, null, fallback, LocaleContextHolder.getLocale());
    }
}
