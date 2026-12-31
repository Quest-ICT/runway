package mx.quest.runway.console;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.util.UriComponentsBuilder;

import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.signin.SsoOperations;
import mx.quest.runway.ops.signin.SsoOperations.CreationView;
import mx.quest.runway.ops.signin.SsoOperations.Finding;
import mx.quest.runway.ops.signin.SsoOperations.ProviderView;
import mx.quest.runway.ops.signin.SsoOperations.UseView;
import mx.quest.runway.recovery.RecoveryLinks;
import mx.quest.runway.security.Roles;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.web.RequestOrigin;

/**
 * Settings → <b>Single sign-on</b> ({@code /__app/sso}): the sign-in providers, and what each console does with each. A form
 * over {@link SsoOperations}, which decides who may change what.
 */
@Controller
public class AppSsoController {

    private static final String SCREEN = "/__app/sso";
    /** Stands for the provider's id in an address shown before there is a provider. */
    private static final String ANY_ID = "<id>";

    /**
     * One console's row under a provider.
     *
     * @param key           names the row, and with a prefix its form, in the page; an underscore divides the provider's id,
     *                      which cannot have one, from the site's
     * @param returnAddress what to register at the provider; empty when the console has no address of its own
     * @param addressNow    for the platform console, the address of this very request when it is another one: the one the
     *                      provider would be sent now; else empty
     */
    public record Row(String key, String siteId, String name, UseView use, String returnAddress, String addressNow,
                      List<String> roles) {
        public boolean used() {
            return use != null;
        }
    }

    /**
     * A provider with a row for the platform console and each site that uses it.
     *
     * @param others the sites that do not, to choose one from
     * @param broken whether nobody can sign in through it because its secret cannot be read here
     * @param closed whether some console refuses passwords all the same
     */
    public record Shown(ProviderView provider, List<Row> rows, List<Site> others, boolean broken, boolean closed) {
    }

    /** A console's return address, before the provider has an id. */
    public record Address(String name, String address) {
    }

    private final SsoOperations operations;
    private final PlatformAuthority platformAuthority;
    private final SiteStore sites;
    private final RecoveryLinks addresses;
    private final MessageSource messages;

    public AppSsoController(SsoOperations operations, PlatformAuthority platformAuthority, SiteStore sites,
                            RecoveryLinks addresses, @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.operations = operations;
        this.platformAuthority = platformAuthority;
        this.sites = sites;
        this.addresses = addresses;
        this.messages = messages;
    }

    /** @param provider with {@code site}, a console to show under that provider though it does not use it yet */
    @GetMapping(SCREEN)
    public String show(@RequestParam(required = false) String provider, @RequestParam(required = false) String site,
                       Authentication authentication, Model model, HttpServletRequest request) {
        platformAuthority.require(authentication);
        boolean readable = operations.readable();
        List<Site> all = sites.findAll();
        List<Shown> shown = new ArrayList<>();
        for (ProviderView one : readable ? operations.list(ConsoleCallers.platform(authentication))
                : List.<ProviderView>of()) {
            shown.add(shown(one, one.id().equals(provider) ? site : null, all, request));
        }
        List<Address> toRegister = new ArrayList<>();
        for (String address : platformAddresses(request, ANY_ID)) {
            toRegister.add(new Address(message("op.realm.application"), address));
        }
        for (Site one : all) {
            siteAddress(one, ANY_ID).ifPresent(address -> toRegister.add(new Address(one.name(), address)));
        }
        model.addAttribute("providers", shown);
        model.addAttribute("returnAddresses", toRegister);
        model.addAttribute("ssoReadable", readable);
        model.addAttribute("ssoAvailable", operations.available());
        model.addAttribute("contentTemplate", "operator/app/sso");
        model.addAttribute("pageTitleKey", "op.sso.title");
        return "operator/op-layout";
    }

    private Shown shown(ProviderView provider, String added, List<Site> all, HttpServletRequest request) {
        List<Row> rows = new ArrayList<>();
        List<Site> others = new ArrayList<>();
        String own = addresses.appBase(request).map(base -> signInAddress(base, "/app/login", provider.id())).orElse("");
        String now = signInAddress(RequestOrigin.of(request), "/app/login", provider.id());
        rows.add(new Row(key(provider.id(), null), null, message("op.realm.application"), use(provider, null), own,
                now.equals(own) ? "" : now, List.of(Roles.SYSTEM_OPERATOR, Roles.SYSTEM_ADMIN)));
        for (Site site : all) {
            UseView use = use(provider, site.id());
            if (use == null && !site.id().equals(added)) {
                others.add(site);
                continue;
            }
            rows.add(new Row(key(provider.id(), site.id()), site.id(), site.name(), use,
                    siteAddress(site, provider.id()).orElse(""), "", List.of(Roles.OPERATOR, Roles.ADMIN)));
        }
        boolean broken = !provider.clientSecretSet();
        return new Shown(provider, rows, others, broken,
                broken && provider.enabled() && provider.uses().stream().anyMatch(UseView::required));
    }

    /** The platform console's addresses to register: its own, and the one this request came to when that is another. */
    private List<String> platformAddresses(HttpServletRequest request, String providerId) {
        return java.util.stream.Stream.concat(addresses.appBase(request).stream(),
                        java.util.stream.Stream.of(RequestOrigin.of(request)))
                .map(base -> signInAddress(base, "/app/login", providerId)).distinct().toList();
    }

    private Optional<String> siteAddress(Site site, String providerId) {
        return addresses.siteBase(site).map(base -> signInAddress(base, "/login", providerId));
    }

    /** Where a provider sends people back: each has an address of its own, so that one cannot answer for another. */
    private static String signInAddress(String base, String loginPath, String providerId) {
        return base + loginPath + "/sso/" + providerId;
    }

    private static String key(String providerId, String siteId) {
        return providerId + "_" + (siteId == null ? "" : siteId);
    }

    private static UseView use(ProviderView provider, String siteId) {
        return provider.uses().stream().filter(use -> Objects.equals(use.siteId(), siteId)).findFirst().orElse(null);
    }

    /**
     * Changes the provider with this id, a secret left empty staying as it is; or adds one, when the form says so
     * ({@code adding}), which refuses an id that is taken.
     */
    @PostMapping(SCREEN)
    public String save(@RequestParam(required = false) String id, @RequestParam(required = false) String name,
                       @RequestParam(required = false) String issuer, @RequestParam(required = false) String clientId,
                       @RequestParam(required = false) String clientSecret,
                       @RequestParam(required = false) String enabled,
                       @RequestParam(required = false) String checksSecondFactor,
                       @RequestParam(required = false) String adding, Authentication authentication,
                       RedirectAttributes redirect) {
        String typed = id == null ? null : id.strip();
        return run(authentication, redirect, SCREEN, () -> say("op.sso.saved", (adding != null
                ? operations.add(ConsoleCallers.platform(authentication), typed, name, issuer, clientId, clientSecret,
                        checksSecondFactor != null, Mode.APPLY)
                : operations.save(ConsoleCallers.platform(authentication), typed, Patch.of(name), Patch.of(issuer),
                        Patch.of(clientId), clientSecret == null || clientSecret.isBlank() ? Patch.keep()
                                : Patch.of(clientSecret), Patch.of(enabled != null),
                        Patch.of(checksSecondFactor != null), Mode.APPLY)).name()));
    }

    /** What one console does with the provider; {@code siteId} is empty for the platform console. */
    @PostMapping(SCREEN + "/{id}/use")
    public String use(@PathVariable String id, @RequestParam(required = false) String siteId,
                      @RequestParam(required = false) String signIn, @RequestParam(required = false) String required,
                      @RequestParam(required = false) String plugins, @RequestParam(required = false) String claim,
                      @RequestParam(required = false) String value, @RequestParam(required = false) String role,
                      Authentication authentication, RedirectAttributes redirect) {
        boolean rule = value != null && !value.isBlank();
        String site = siteId == null || siteId.isBlank() ? null : siteId;
        return run(authentication, redirect, rowOf(id, site), () -> say("op.sso.saved", operations.use(
                ConsoleCallers.platform(authentication), id, site, signIn != null, required != null,
                rule ? new CreationView(claim, value, role) : null, plugins != null, Mode.APPLY).name()));
    }

    /** The screen, at the row that was saved: a console that no longer uses the provider is shown once more. */
    private static String rowOf(String providerId, String siteId) {
        UriComponentsBuilder address = UriComponentsBuilder.fromPath(SCREEN);
        if (siteId != null) {
            address.queryParam("provider", "{provider}").queryParam("site", "{site}");
        }
        address.fragment("so-row_{row}");
        String row = key(providerId, siteId);
        return address.encode().build(siteId == null ? new Object[] {row} : new Object[] {providerId, siteId, row})
                .toString();
    }

    @PostMapping(SCREEN + "/{id}/check")
    public String check(@PathVariable String id, Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            Optional<Finding> wrong = operations.check(ConsoleCallers.platform(authentication), id);
            redirect.addFlashAttribute(wrong.isEmpty() ? "flash" : "error", message(wrong.map(found ->
                    "op.sso.check." + found.fault().name().toLowerCase(java.util.Locale.ROOT)).orElse("op.sso.checked")));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        }
        return "redirect:" + SCREEN;
    }

    @PostMapping(SCREEN + "/{id}/remove")
    public String remove(@PathVariable String id, Authentication authentication, RedirectAttributes redirect) {
        return run(authentication, redirect, SCREEN, () -> say("op.sso.removed", operations.remove(
                ConsoleCallers.platform(authentication), id, Mode.APPLY).name()));
    }

    private String run(Authentication authentication, RedirectAttributes redirect, String back, Supplier<String> change) {
        platformAuthority.require(authentication);
        try {
            redirect.addFlashAttribute("flash", change.get());
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        }
        return "redirect:" + back;
    }

    private String message(String key) {
        return messages.getMessage(key, null, key, LocaleContextHolder.getLocale());
    }

    private String say(String key, String what) {
        return messages.getMessage(key, new Object[] {what}, key, LocaleContextHolder.getLocale());
    }
}
