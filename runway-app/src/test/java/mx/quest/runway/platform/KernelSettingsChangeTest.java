package mx.quest.runway.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import mx.quest.runway.crypto.AesGcmSecretCipher;
import mx.quest.runway.plugin.PluginSettingDef;
import mx.quest.runway.plugin.PluginSettingsService.RenderedSetting;
import mx.quest.runway.plugin.SettingValidationException;
import mx.quest.runway.security.RunwaySecurityProperties;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * A kernel settings change checks what it changes: a stored value today's checks refuse stays in force and does not
 * stop another key, on the console's form as through the API, in a dry run as in a save. Copying a host value makes
 * the same checks in both modes.
 */
class KernelSettingsChangeTest {

    private static final String LEGACY = "'self' https://cdn.example; script-src https://other.example";

    private final PlatformSettingsStore store = TestPlatformSettings.empty();

    private KernelSettingsService service(Map<String, Object> hostEnv) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        hostEnv));
        return new KernelSettingsService(store, new HostSettings(env), env,
                new AesGcmSecretCipher(new RunwaySecurityProperties()));
    }

    private void stored(Map<String, String> settings) {
        store.update(current -> current.withSettings(settings));
    }

    /** What the console's form posts when nobody touched it. */
    private static Map<String, String> asShown(KernelSettingsService settings, String screen) {
        Map<String, String> form = new HashMap<>();
        for (RenderedSetting shown : settings.render(screen)) {
            PluginSettingDef def = shown.def();
            form.put(def.key(), "secret".equals(def.type()) ? "" : shown.value());
        }
        return form;
    }

    @Test
    void aStoredValueTheChecksRefuseStopsNeitherAnotherKeyNorTheForm() {
        stored(Map.of("runway.csp.img-src", LEGACY));
        KernelSettingsService settings = service(Map.of());
        Map<String, String> cidr = Map.of("runway.proxy.trusted-cidrs", "10.0.0.5/32");

        assertEquals(List.of("runway.proxy.trusted-cidrs"), settings.changeNamed(cidr, false));
        assertEquals(Map.of("runway.csp.img-src", LEGACY), store.get().settings(), "a dry run writes nothing");
        assertEquals(List.of("runway.proxy.trusted-cidrs"), settings.changeNamed(cidr, true));
        assertEquals(Map.of("runway.csp.img-src", LEGACY, "runway.proxy.trusted-cidrs", "10.0.0.5/32"),
                store.get().settings());

        Map<String, String> form = asShown(settings, "server");
        form.put("runway.proxy.trusted-cidrs", "10.0.0.6/32");
        assertEquals(List.of("runway.proxy.trusted-cidrs"), settings.change(Map.of("server", form), true));
        assertEquals(LEGACY, store.get().settings().get("runway.csp.img-src"));

        for (boolean apply : new boolean[] {false, true}) {
            assertEquals("runway.csp.img-src", assertThrows(SettingValidationException.class,
                    () -> settings.changeNamed(Map.of("runway.csp.img-src", LEGACY + "x"), apply)).key());
        }
        form.put("runway.csp.img-src", LEGACY + "x");
        assertThrows(SettingValidationException.class, () -> settings.change(Map.of("server", form), true));
        Map<String, String> toDefault = new HashMap<>();
        toDefault.put("runway.csp.img-src", null);
        assertEquals(List.of("runway.csp.img-src"), settings.changeNamed(toDefault, true), "null: the default");
    }

    @Test
    void aPairThatAlreadyDisagreesIsCheckedOnlyWhenOneOfItMoves() {
        stored(Map.of("server.jetty.threads.min", "50"));
        KernelSettingsService settings = service(Map.of("SERVER_JETTY_THREADS_MAX", "20")); // the host lowered it since
        assertEquals(List.of("runway.csp.mode"), settings.changeNamed(Map.of("runway.csp.mode", "off"), true));
        assertEquals("server.jetty.threads.min", assertThrows(SettingValidationException.class,
                () -> settings.changeNamed(Map.of("server.jetty.threads.min", "40"), false)).key());
        assertEquals(List.of("server.jetty.threads.min"),
                settings.changeNamed(Map.of("server.jetty.threads.min", "10"), true));
    }

    @Test
    void aDryRunOfACopyMakesTheChecksOfACopy() {
        KernelSettingsService settings = service(Map.of("RUNWAY_CSP_IMGSRC", "'self'; script-src x",
                "RUNWAY_PROXY_TRUSTEDCIDRS", "10.0.0.5/32"));
        for (boolean apply : new boolean[] {false, true}) {
            assertEquals("runway.csp.img-src", assertThrows(SettingValidationException.class,
                    () -> settings.adopt("runway.csp.img-src", apply)).key());
        }
        assertEquals(KernelSettingsService.Adopted.STORED, settings.adopt("runway.proxy.trusted-cidrs", false));
        assertEquals(Map.of(), store.get().settings());
        assertEquals(KernelSettingsService.Adopted.STORED, settings.adopt("runway.proxy.trusted-cidrs", true));
        assertEquals(Map.of("runway.proxy.trusted-cidrs", "10.0.0.5/32"), store.get().settings());
    }
}
