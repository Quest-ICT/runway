package mx.quest.protection;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import mx.quest.runway.authz.AuthorizationService;
import mx.quest.runway.authz.AuthzExpressions;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.CidrSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * The DoS screen is gated on the plugin's own {@code protection|settings} control point (app realm): a principal
 * who fails the check is denied on GET and on both POSTs; one who passes reaches the controller (a {@code 3xx}
 * redirect). Proves the gate is wired and that block/unblock are reachable when authorized.
 */
@SpringJUnitWebConfig(DosScreenGatingTest.Config.class)
class DosScreenGatingTest {

    private static final Permission APP_SETTINGS = new Permission("protection|settings", Realm.APPLICATION);

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private AuthorizationService authorization;
    @Autowired
    private mx.quest.runway.log.AppActivityLog activity;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
        org.mockito.Mockito.reset(authorization);
        // The blocklist bean is shared by the tests: leave no range behind, even after a failed assertion.
        IpBlocklist blocklist = context.getBean(IpBlocklist.class);
        for (String range : List.of("0.0.0.0/1", "128.0.0.0/1", "10.0.0.0/7")) {
            blocklist.unblock(range);
        }
    }

    private static void signIn() {
        User user = new User("op1", "op", "", "Op", "", true, false, Realm.APPLICATION, Set.of(), List.of());
        RunwayUserDetails details = new RunwayUserDetails(user);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(details, "n/a", details.getAuthorities()));
    }

    private static void assertDenied(org.junit.jupiter.api.function.Executable action) {
        Throwable thrown = org.junit.jupiter.api.Assertions.assertThrows(Throwable.class, action);
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.security.authorization.AuthorizationDeniedException) {
                return;
            }
        }
        org.junit.jupiter.api.Assertions.fail("expected an AuthorizationDeniedException, got: " + thrown);
    }

    @Test
    void theScreenForbidsAPrincipalWithoutTheControlPoint() {
        signIn();
        when(authorization.mayAccess(any(), eq(APP_SETTINGS), any())).thenReturn(false);
        assertDenied(() -> mvc.perform(get("/__app/dos")));
        assertDenied(() -> mvc.perform(post("/__app/dos/block").param("ip", "203.0.113.7")));
        assertDenied(() -> mvc.perform(post("/__app/dos/unblock").param("ip", "203.0.113.7")));
    }

    @Test
    void aManualBlockAndUnblockRoundTripWhenAuthorized() throws Exception {
        signIn();
        when(authorization.mayAccess(any(), eq(APP_SETTINGS), any())).thenReturn(true);

        IpBlocklist blocklist = context.getBean(IpBlocklist.class);

        clearInvocations(activity);
        mvc.perform(post("/__app/dos/block").param("ip", "203.0.113.7").param("seconds", "900")
                        .param("reason", "abuse").with(r -> { r.setRemoteAddr("10.9.9.9"); return r; }))
                .andExpect(status().is3xxRedirection());
        org.junit.jupiter.api.Assertions.assertTrue(blocklist.isBlocked("203.0.113.7"),
                "the authorized block reached the controller and blocked the IP");
        // The screen writes the line the admin API writes, under the operator's name.
        verify(activity).record("op", "protection.ip-blocked", "203.0.113.7 900s");

        mvc.perform(post("/__app/dos/unblock").param("ip", "203.0.113.7"))
                .andExpect(status().is3xxRedirection());
        org.junit.jupiter.api.Assertions.assertFalse(blocklist.isBlocked("203.0.113.7"),
                "the authorized unblock removed the IP");
        verify(activity).record("op", "protection.ip-unblocked", "203.0.113.7");

        // An IPv6 address typed the short way lifts the block the rate limiter set on its network.
        blocklist.block("[2001:db8:42:0:0:0:0:7]", 900, "auto", false);
        mvc.perform(post("/__app/dos/unblock").param("ip", "2001:db8:42::7"))
                .andExpect(flash().attribute("flash", "Address unblocked."));
        org.junit.jupiter.api.Assertions.assertFalse(blocklist.isBlocked("[2001:db8:42:0:0:0:0:7]"));

        // Unblocking an address that is not blocked changes nothing and writes nothing.
        clearInvocations(activity);
        mvc.perform(post("/__app/dos/unblock").param("ip", "203.0.113.7"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attribute("error", "That address was not blocked."))
                .andExpect(flash().attributeCount(1));
        verify(activity, never()).record(any(), any(), any());
    }

    /** A block that applies but could not be stored is not reported as simply done. */
    @Test
    @SuppressWarnings("unchecked")
    void theScreenSaysWhenABlockCouldNotBeStored() throws Exception {
        IpBlocklist blocklist = mock(IpBlocklist.class);
        AuthorizationService all = mock(AuthorizationService.class);
        when(all.mayAccess(any(), any(), any())).thenReturn(true);
        when(blocklist.block(any(), org.mockito.ArgumentMatchers.anyLong(), any(),
                org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(true);
        when(blocklist.isUnsaved("203.0.113.7")).thenReturn(true);
        IpBlocklist.Entry entry = new IpBlocklist.Entry("203.0.113.7", "x", 0, true);
        when(blocklist.named("203.0.113.7")).thenReturn(entry);
        when(blocklist.page(any(), org.mockito.ArgumentMatchers.anyInt(), any()))
                .thenReturn(new IpBlocklist.Page(List.of(entry), null, 1, 0));
        TokenBucketRateLimiter limiter = mock(TokenBucketRateLimiter.class);
        DosController screen = new DosController(limiter, blocklist, new ProtectionOperations(
                new mx.quest.runway.ops.OperationGuard(all), mock(ProtectionConfigStore.class), blocklist, limiter,
                activity, mock(mx.quest.runway.log.SiteLogService.class)),
                new org.springframework.context.support.StaticMessageSource());
        signIn();
        var blocked = new org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap();
        screen.block("203.0.113.7", 0, null, new org.springframework.mock.web.MockHttpServletRequest(), blocked);
        var lifted = new org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap();
        screen.unblock("203.0.113.7", lifted);
        for (var flash : List.of(blocked.getFlashAttributes(), lifted.getFlashAttributes())) {
            org.junit.jupiter.api.Assertions.assertEquals(Set.of("error"), flash.keySet());
            org.junit.jupiter.api.Assertions.assertTrue(String.valueOf(flash.get("error")).contains("not be saved"));
        }
        var model = new org.springframework.ui.ExtendedModelMap();
        screen.view(null, model);
        org.junit.jupiter.api.Assertions.assertEquals("manual, not saved yet",
                ((List<DosController.BlockRow>) model.get("blocks")).get(0).source());
    }

    /** During a flood the screen shows a page of the blocks, says how many there are and links to the rest. */
    @Test
    @SuppressWarnings("unchecked")
    void theScreenShowsTheBlocksAPageAtATime() throws Exception {
        signIn();
        when(authorization.mayAccess(any(), eq(APP_SETTINGS), any())).thenReturn(true);
        IpBlocklist blocklist = context.getBean(IpBlocklist.class);
        int blocks = 2 * DosController.PAGE + 1;
        for (int i = 0; i < blocks; i++) {
            blocklist.block("198.18." + i / 256 + "." + i % 256, 600, "auto", false);
        }
        try {
            Set<String> seen = new java.util.HashSet<>();
            java.net.URI next = java.net.URI.create("/__app/dos");
            int pages = 0;
            while (next != null) {
                java.util.Map<String, Object> model = mvc.perform(get(next)).andReturn().getModelAndView().getModel();
                List<DosController.BlockRow> rows = (List<DosController.BlockRow>) model.get("blocks");
                org.junit.jupiter.api.Assertions.assertTrue(rows.size() <= DosController.PAGE);
                rows.forEach(row -> seen.add(row.ip()));
                org.junit.jupiter.api.Assertions.assertEquals("Showing " + rows.size() + " of " + blocks + " blocks.",
                        model.get("blocksShown"));
                org.junit.jupiter.api.Assertions.assertEquals(pages > 0, model.get("blocksFirst") != null);
                next = model.get("blocksNext") == null ? null
                        : java.net.URI.create(String.valueOf(model.get("blocksNext")));
                pages++;
            }
            org.junit.jupiter.api.Assertions.assertEquals(3, pages);
            org.junit.jupiter.api.Assertions.assertEquals(blocks, seen.size());
            mvc.perform(get("/__app/dos").param("cursor", "junk")).andExpect(status().isOk());
        } finally {
            blocklist.list().forEach(entry -> blocklist.unblock(entry.ip()));
        }
    }

    @Test
    void blockingYourOwnGatedIpIsRefused() throws Exception {
        signIn();
        when(authorization.mayAccess(any(), eq(APP_SETTINGS), any())).thenReturn(true);
        IpBlocklist blocklist = context.getBean(IpBlocklist.class);

        mvc.perform(post("/__app/dos/block").param("ip", "10.9.9.9")
                        .with(r -> { r.setRemoteAddr("10.9.9.9"); return r; }))
                .andExpect(status().is3xxRedirection());
        org.junit.jupiter.api.Assertions.assertFalse(blocklist.isBlocked("10.9.9.9"),
                "the controller refuses to block the operator's own address");
        verify(activity, never()).record(any(), eq("protection.ip-blocked"), eq("10.9.9.9 900s"));
    }

    @Test
    void theScreenAppliesTheApisRulesToABlock() throws Exception {
        signIn();
        when(authorization.mayAccess(any(), eq(APP_SETTINGS), any())).thenReturn(true);
        IpBlocklist blocklist = context.getBean(IpBlocklist.class);
        clearInvocations(activity);

        // A range wider than /8 needs MANAGE_PROTECTION, which this operator lacks.
        mvc.perform(post("/__app/dos/block").param("ip", "10.0.0.0/7").param("seconds", "0")
                        .with(r -> { r.setRemoteAddr("192.0.2.9"); return r; }))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attribute("error", org.hamcrest.Matchers.containsString("MANAGE_PROTECTION")));
        org.junit.jupiter.api.Assertions.assertFalse(blocklist.isBlocked("10.1.2.3"), "the wide range was refused");

        // Two halves that together cover every IPv4 address, from an operator with the capability.
        org.mockito.Mockito.reset(authorization);
        when(authorization.mayAccess(any(), any(), any())).thenReturn(true);
        mvc.perform(post("/__app/dos/block").param("ip", "0.0.0.0/1").param("seconds", "0")
                        .with(r -> { r.setRemoteAddr("2001:db8::9"); return r; }))
                .andExpect(flash().attributeExists("flash"));
        mvc.perform(post("/__app/dos/block").param("ip", "128.0.0.0/1").param("seconds", "0")
                        .with(r -> { r.setRemoteAddr("2001:db8::9"); return r; }))
                .andExpect(flash().attribute("error", org.hamcrest.Matchers.containsString("everyone")));
        org.junit.jupiter.api.Assertions.assertFalse(blocklist.isBlocked("198.51.100.1"),
                "the second half was refused");
        blocklist.unblock("0.0.0.0/1");

        // An over-long reason, and a duration past a year.
        mvc.perform(post("/__app/dos/block").param("ip", "203.0.113.9").param("reason", "r".repeat(501)))
                .andExpect(flash().attribute("error", org.hamcrest.Matchers.containsString("500")));
        mvc.perform(post("/__app/dos/block").param("ip", "203.0.113.9").param("seconds", "-5"))
                .andExpect(flash().attribute("error", org.hamcrest.Matchers.containsString("seconds")));
        org.junit.jupiter.api.Assertions.assertFalse(blocklist.isBlocked("203.0.113.9"));
        verify(activity, never()).record(any(), eq("protection.ip-blocked"), eq("128.0.0.0/1 indefinite"));
        verify(activity, never()).record(any(), eq("protection.ip-blocked"), eq("10.0.0.0/7 indefinite"));
    }

    /** A minimal web context: method security on, permit-all chain, the authz expression, the DoS controller. */
    @Configuration
    @org.springframework.web.servlet.config.annotation.EnableWebMvc
    @EnableWebSecurity
    @EnableMethodSecurity
    static class Config {

        @Bean
        SecurityFilterChain chain(HttpSecurity http) throws Exception {
            http.csrf(c -> c.disable()).authorizeHttpRequests(a -> a.anyRequest().permitAll());
            return http.build();
        }

        @Bean
        AuthorizationService authorizationService() {
            return mock(AuthorizationService.class);
        }

        @Bean
        PermissionCatalog permissionCatalog() {
            PermissionCatalog catalog = mock(PermissionCatalog.class);
            when(catalog.find("protection|settings")).thenReturn(Optional.of(APP_SETTINGS));
            return catalog;
        }

        @Bean
        SiteResolver siteResolver() {
            Site site = mock(Site.class);
            when(site.id()).thenReturn("acme");
            SiteResolver resolver = mock(SiteResolver.class);
            when(resolver.current()).thenReturn(Optional.of(site));
            return resolver;
        }

        @Bean("authz")
        AuthzExpressions authz(AuthorizationService authz, PermissionCatalog catalog, SiteResolver siteResolver) {
            return new AuthzExpressions(authz, catalog, siteResolver);
        }

        @Bean
        IpBlocklist blocklist() {
            Path file = Path.of(System.getProperty("java.io.tmpdir"),
                    "runway-dos-gating-" + System.nanoTime() + ".yml");
            return new IpBlocklist(file, new YamlStore(), CidrSet.of(List.of()),
                    () -> System.currentTimeMillis() / 1000L);
        }

        @Bean
        TokenBucketRateLimiter limiter(IpBlocklist blocklist) {
            return new TokenBucketRateLimiter(120, 2.0, 1_000, () -> 0L, blocklist,
                    new TokenBucketRateLimiter.AutoBlock(false, 60, 60, 900), () -> 0L);
        }

        @Bean
        ProtectionOperations operations(AuthorizationService authorization, IpBlocklist blocklist,
                TokenBucketRateLimiter limiter, mx.quest.runway.log.AppActivityLog activity) {
            return new ProtectionOperations(new mx.quest.runway.ops.OperationGuard(authorization),
                    mock(ProtectionConfigStore.class), blocklist, limiter, activity,
                    mock(mx.quest.runway.log.SiteLogService.class));
        }

        @Bean
        DosController dosController(TokenBucketRateLimiter limiter, IpBlocklist blocklist,
                ProtectionOperations operations,
                @org.springframework.beans.factory.annotation.Qualifier("operatorAwareMessageSource")
                org.springframework.context.MessageSource messages) {
            return new DosController(limiter, blocklist, operations, messages);
        }

        @Bean
        mx.quest.runway.log.AppActivityLog activity() {
            return mock(mx.quest.runway.log.AppActivityLog.class);
        }

        @Bean("operatorAwareMessageSource")
        org.springframework.context.MessageSource messages() {
            return new org.springframework.context.support.StaticMessageSource();
        }
    }
}
