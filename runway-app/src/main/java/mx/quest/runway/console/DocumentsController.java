package mx.quest.runway.console;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import mx.quest.runway.document.DocumentService;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.content.DocumentOperations;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.site.SiteViews;
import mx.quest.runway.storage.IncomingFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.util.UriUtils;

/**
 * The tenant console's documents screen ({@code /__admin/documents}): a site manager uploads, lists, deletes,
 * and enables/disables the site's downloadable files (its {@code static/doc/} area). Gated by the grantable
 * {@code MANAGE_DOCUMENTS} permission (narrower than {@code CONFIGURE_SITE}). Documents are served publicly as
 * {@code nosniff} attachments; a <em>disabled</em> document is withheld (404) without being deleted.
 */
@Controller
public class DocumentsController {

    private static final Logger log = LoggerFactory.getLogger(DocumentsController.class);

    private final SiteResolver siteResolver;
    private final DocumentService documents;
    private final DocumentOperations operations;
    private final MessageSource messages;

    public DocumentsController(SiteResolver siteResolver, DocumentService documents, DocumentOperations operations,
                               @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.siteResolver = siteResolver;
        this.documents = documents;
        this.operations = operations;
        this.messages = messages;
    }

    /** One row of the list. The link names the site's public address: visitors get documents there, not here. */
    public record Row(String path, String displaySize, long sizeBytes, boolean disabled, String publicUrl) {
    }

    @GetMapping("/__admin/documents")
    @PreAuthorize("@authz.may('MANAGE_DOCUMENTS')")
    public String list(Model model) {
        String siteId = currentSiteId();
        String origin = siteResolver.current().map(SiteViews::publicPrefix).orElse("");
        List<Row> docs;
        try {
            docs = documents.list(siteId).stream().map(d -> new Row(d.path(), d.displaySize(), d.sizeBytes(),
                    d.disabled(), origin + "/static/doc/" + UriUtils.encodePath(d.path(), StandardCharsets.UTF_8)))
                    .toList();
        } catch (IOException e) {
            log.warn("could not list documents for {}", siteId, e);
            docs = List.of();
            model.addAttribute("error", message("op.documents.listFailed", "Could not list documents."));
        }
        model.addAttribute("documents", docs);
        model.addAttribute("maxSize", mx.quest.runway.web.UploadLimits.describe(documents.maxDocBytes()));
        model.addAttribute("contentTemplate", "operator/admin/documents");
        model.addAttribute("pageTitleKey", "op.documents.title");
        return "operator/op-layout";
    }

    @PostMapping("/__admin/documents/upload")
    @PreAuthorize("@authz.may('MANAGE_DOCUMENTS')")
    public String upload(@RequestParam("file") MultipartFile file, Authentication authentication,
                         RedirectAttributes redirect) {
        if (file == null || file.isEmpty()) {
            redirect.addFlashAttribute("error", message("op.documents.noFile", "Choose a file."));
            return "redirect:/__admin/documents";
        }
        try {
            String siteId = currentSiteId();
            // The screen has always replaced a document of the same name.
            operations.upload(ConsoleCallers.person(authentication, siteId), siteId, file.getOriginalFilename(),
                    IncomingFile.of(file.getSize(), file::getInputStream), true, Mode.APPLY);
            redirect.addFlashAttribute("flash", message("op.documents.uploaded", "Document uploaded."));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (UncheckedIOException e) {
            redirect.addFlashAttribute("error", message("op.documents.failed", "Could not save the document."));
        }
        return "redirect:/__admin/documents";
    }

    @PostMapping("/__admin/documents/delete")
    @PreAuthorize("@authz.may('MANAGE_DOCUMENTS')")
    public String delete(@RequestParam String path, Authentication authentication, RedirectAttributes redirect) {
        try {
            String siteId = currentSiteId();
            operations.delete(ConsoleCallers.person(authentication, siteId), siteId, path, Mode.APPLY);
            redirect.addFlashAttribute("flash", message("op.documents.deleted", "Document deleted."));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (UncheckedIOException e) {
            redirect.addFlashAttribute("error", message("op.documents.failed", "Could not delete the document."));
        }
        return "redirect:/__admin/documents";
    }

    @PostMapping("/__admin/documents/toggle")
    @PreAuthorize("@authz.may('MANAGE_DOCUMENTS')")
    public String toggle(@RequestParam String path, @RequestParam(defaultValue = "false") boolean disable,
                         Authentication authentication, RedirectAttributes redirect) {
        try {
            String siteId = currentSiteId();
            operations.setDisabled(ConsoleCallers.person(authentication, siteId), siteId, path, disable, Mode.APPLY);
            redirect.addFlashAttribute("flash", disable
                    ? message("op.documents.disabledMsg", "Document disabled.")
                    : message("op.documents.enabledMsg", "Document enabled."));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (UncheckedIOException e) {
            redirect.addFlashAttribute("error", message("op.documents.failed", "Could not update the document."));
        }
        return "redirect:/__admin/documents";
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
