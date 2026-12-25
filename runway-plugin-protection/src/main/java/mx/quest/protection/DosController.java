package mx.quest.protection;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import mx.quest.runway.console.ConsoleCallers;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.spi.service.ConsoleScreen;
import mx.quest.runway.web.ClientIp;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * The application-realm <b>DoS activity</b> screen ({@code /__app/dos}) — the operator's live view of the abuse
 * floor: the busiest <b>rate-limit offenders</b> (IP + recent-429 count, from the {@link TokenBucketRateLimiter})
 * and the current {@link IpBlocklist} (each entry's IP, reason, manual/auto source and expiry), with an
 * <b>Unblock</b> action per entry and a small form to <b>Block</b> an IP/CIDR manually.
 *
 * <p>App-level platform concern — never a per-tenant surface. Gated by the plugin's own {@code protection|settings}
 * control point (app realm; the app master/wildcard admin always passes), exactly like the app Protection screen.
 * Renders inside the kernel {@code op-layout} shell as a {@link ConsoleScreen} (the SPI's shell seam), supplying only
 * its {@code contentTemplate} + {@code pageTitleKey}.
 *
 * <p><b>Safety rail.</b> Block and unblock go through {@link ProtectionOperations#block} and
 * {@link ProtectionOperations#unblock}, so the screen applies exactly the admin API's rules and writes the same
 * activity lines: a block refuses the operator's own address, any allowlisted or loopback one, a malformed one, a
 * range that covers every address alone or with the blocks in force, a range wider than {@code /8} (IPv4) or
 * {@code /32} (IPv6) or too many ranges together without {@code MANAGE_PROTECTION}, a duration over a year, an
 * over-long reason, and a new block once the manual blocks in force are at their limit. A refusal is shown as the
 * error flash, in the operator's language. A manual block persists; an unblock removes it, and says so when there was
 * none.
 *
 * <p>The blocks are shown a page at a time, {@value #PAGE} rows, so the screen stays usable during a flood.
 */
@Controller
@ConsoleScreen
public class DosController {

    /** Displayed-timestamp format for a block's expiry (local zone), matching the listing-table date convention. */
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    /** The most blocks one page of the screen shows. */
    static final int PAGE = 200;

    private final TokenBucketRateLimiter limiter;
    private final IpBlocklist blocklist;
    private final ProtectionOperations operations;
    private final MessageSource messages;

    public DosController(TokenBucketRateLimiter limiter, IpBlocklist blocklist, ProtectionOperations operations,
                         @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.limiter = limiter;
        this.blocklist = blocklist;
        this.operations = operations;
        this.messages = messages;
    }

    @GetMapping("/__app/dos")
    @PreAuthorize("@authz.may('protection|settings')")
    public String view(@RequestParam(required = false) String cursor, Model model) {
        IpBlocklist.Page page;
        try {
            page = blocklist.page(null, PAGE, cursor);
        } catch (IllegalArgumentException notACursor) {
            page = blocklist.page(null, PAGE, null); // a mistyped link shows the first page
        }
        List<OffenderRow> offenders = new ArrayList<>();
        for (TokenBucketRateLimiter.Offender o : limiter.topOffenders(50)) {
            offenders.add(new OffenderRow(o.ip(), o.requests(), o.throttled(), blocklist.isBlocked(o.ip())));
        }
        List<BlockRow> blocks = new ArrayList<>();
        for (IpBlocklist.Entry b : page.entries()) {
            String until = b.indefinite()
                    ? message("dos.block.indefinite", "indefinite")
                    : TS.format(Instant.ofEpochSecond(b.untilEpochSeconds()));
            String source = !b.manual() ? message("dos.source.auto", "auto")
                    : blocklist.isUnsaved(b.ip()) ? message("dos.source.unsaved", "manual, not saved yet")
                    : message("dos.source.manual", "manual");
            blocks.add(new BlockRow(b.ip(), b.reason() == null ? "" : b.reason(), source, until, b.manual()));
        }
        // Reading the page prunes lapsed entries, so the history below is current only because it ran first.
        List<EndedRow> ended = new ArrayList<>();
        for (IpBlocklist.Lapsed e : blocklist.recentlyEnded()) {
            ended.add(new EndedRow(e.ip(), e.reason() == null ? "" : e.reason(),
                    e.manual() ? message("dos.source.manual", "manual") : message("dos.source.auto", "auto"),
                    TS.format(Instant.ofEpochSecond(e.endedAt()))));
        }

        model.addAttribute("offenders", offenders);
        model.addAttribute("blocks", blocks);
        model.addAttribute("ended", ended);
        int total = page.manualTotal() + page.automaticTotal();
        boolean first = cursor == null || cursor.isBlank();
        // The count is worth a line only when this page does not show every block.
        model.addAttribute("blocksShown", total > blocks.size() ? messages.getMessage("dos.blocks.shown",
                new Object[] {blocks.size(), total, page.manualTotal(), page.automaticTotal()},
                "Showing " + blocks.size() + " of " + total + " blocks.", LocaleContextHolder.getLocale()) : null);
        model.addAttribute("blocksNext", page.next() == null ? null : UriComponentsBuilder.fromPath("/__app/dos")
                .queryParam("cursor", "{cursor}").encode().buildAndExpand(page.next()).toUriString());
        model.addAttribute("blocksFirst", first ? null : "/__app/dos");
        model.addAttribute(ConsoleScreen.CONTENT_TEMPLATE, "__plugin__/protection/app-dos");
        model.addAttribute(ConsoleScreen.PAGE_TITLE_KEY, "dos.screen.title");
        return ConsoleScreen.LAYOUT_VIEW;
    }

    @PostMapping("/__app/dos/block")
    @PreAuthorize("@authz.may('protection|settings')")
    public String block(@RequestParam(required = false) String ip,
                        @RequestParam(defaultValue = "900") long seconds,
                        @RequestParam(required = false) String reason,
                        HttpServletRequest request,
                        RedirectAttributes redirect) {
        String target = ip == null ? "" : ip.trim();
        if (target.isBlank()) {
            redirect.addFlashAttribute("error", message("dos.block.blank", "Enter an IP address or CIDR to block."));
            return "redirect:/__app/dos";
        }
        String why = (reason == null || reason.isBlank()) ? message("dos.source.manual", "manual") : reason;
        try {
            boolean unsaved = operations.block(ProtectionOperations.consoleCaller(null), target, seconds, why,
                    ClientIp.of(request), Mode.APPLY).unsaved();
            if (unsaved) {
                redirect.addFlashAttribute("error", message("dos.block.unsaved", "The address is blocked on this "
                        + "server, but the block could not be saved."));
            } else {
                redirect.addFlashAttribute("flash", message("dos.block.done", "Address blocked."));
            }
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        }
        return "redirect:/__app/dos";
    }

    @PostMapping("/__app/dos/unblock")
    @PreAuthorize("@authz.may('protection|settings')")
    public String unblock(@RequestParam(required = false) String ip, RedirectAttributes redirect) {
        if (ip != null && !ip.isBlank()) {
            try {
                ProtectionOperations.Unblocked result =
                        operations.unblock(ProtectionOperations.consoleCaller(null), ip, Mode.APPLY);
                if (result.unsaved()) {
                    redirect.addFlashAttribute("error", message("dos.unblock.unsaved", "The address is unblocked on "
                            + "this server, but that could not be saved."));
                } else if (result.removed()) {
                    redirect.addFlashAttribute("flash", message("dos.unblock.done", "Address unblocked."));
                } else {
                    redirect.addFlashAttribute("error", message("dos.unblock.none", "That address was not blocked."));
                }
            } catch (OperationException refused) {
                redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
            }
        }
        return "redirect:/__app/dos";
    }

    private String message(String key, String fallback) {
        return messages.getMessage(key, null, fallback, LocaleContextHolder.getLocale());
    }

    /** A rate-limit offender row for the screen: the IP, its total requests, its throttled (429) count, blocked?. */
    public record OffenderRow(String ip, long requests, long throttled, boolean blocked) {
    }

    /**
     * A block that is no longer in force: what it was, and when it ended.
     *
     * <p>An auto-block lasts fifteen minutes by default, so an operator asking "was the guard doing anything
     * when the site was slow at three?" arrives to an empty blocklist and no way to tell. The evidence
     * deleted itself at exactly the rate that makes it hardest to catch.
     */
    public record EndedRow(String ip, String reason, String source, String endedAt) {
    }

    /** A blocklist row for the screen: the IP/CIDR, reason, source (manual/auto), expiry text, and manual flag. */
    public record BlockRow(String ip, String reason, String source, String until, boolean manual) {
    }
}
