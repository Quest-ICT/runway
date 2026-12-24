package mx.quest.runway.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import mx.quest.runway.ops.platform.KernelSettingsOperations;
import mx.quest.runway.ops.plugins.PluginOperations;
import mx.quest.runway.ops.plugins.SitePluginOperations;
import org.junit.jupiter.api.Test;

/**
 * The settings writes that read the stored values, merge a change of some keys and save the whole set must run one
 * at a time: two changes of different keys at the same moment would otherwise each save the other's keys at their
 * old values, and both would answer success. Each public write opens a host write scope and calls its
 * {@code synchronized} {@code …Locked} twin, so plugin callbacks run after the lock is released, never under it.
 * Pinned by modifier, so a refactor that drops the lock fails here.
 */
class SettingsWritesAreSerializedTest {

    private static final Map<Class<?>, List<String>> WRITES = Map.of(
            KernelSettingsOperations.class, List.of("updateLocked", "saveScreenLocked", "adoptLocked"),
            PluginOperations.class, List.of("updateSettingsLocked", "saveSettingsFormLocked"),
            SitePluginOperations.class, List.of("updateSettingsLocked", "saveSettingsFormLocked",
                    "updateWidgetLocked", "saveWidgetFormLocked"));

    @Test
    void everyReadMergeWriteIsSynchronized() {
        WRITES.forEach((type, names) -> names.forEach(name -> {
            List<Method> methods = Arrays.stream(type.getDeclaredMethods())
                    .filter(m -> m.getName().equals(name)).toList();
            assertThat(methods).as(type.getSimpleName() + "." + name).isNotEmpty();
            methods.forEach(m -> assertThat(Modifier.isSynchronized(m.getModifiers()))
                    .as(type.getSimpleName() + "." + name + " is synchronized").isTrue());
        }));
    }
}
