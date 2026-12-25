package mx.quest.runway.ops.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.plugin.LoadedPlugin;
import mx.quest.runway.plugin.PluginAdminService;
import mx.quest.runway.plugin.PluginDescriptor;
import mx.quest.runway.plugin.PluginSettingsService;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.StaticMessageSource;

/**
 * Enabling, disabling, retrying and uninstalling over a real plugins folder: a dry run and the change give the same
 * answer whatever the plugin's state, what is already done is neither done nor logged again, a plugin with an install
 * on its way is left alone, and a server that cannot write says so.
 */
class PluginOperationsTest {

    @TempDir
    Path external;

    private final AppActivityLog activity = mock(AppActivityLog.class);
    private final Caller caller = Caller.person(new RunwayUserDetails(new User("app-master", "root", "-", "Root", "",
            true, true, Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of())), null);
    private PluginAdminService service;
    private PluginOperations ops;

    @BeforeEach
    void setUp() throws IOException {
        folder("runner", "id: runner\nversion: 1.0.0\n");
        folder("idle", "id: idle\nversion: 1.0.0\n");
        LoadedPlugin running;
        try (var in = Files.newInputStream(external.resolve("plugins/runner/plugin.yml"))) {
            running = new LoadedPlugin(PluginDescriptor.read(in), external.resolve("plugins/runner"));
        }
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        service = spy(new PluginAdminService(StorageLayout.from(props), () -> List.of(running), 1_000_000L));
        ops = new PluginOperations(mock(OperationGuard.class), service, mock(PluginSettingsService.class),
                mock(PermissionCatalog.class), activity, new StaticMessageSource());
    }

    private void folder(String id, String descriptor) throws IOException {
        Files.writeString(Files.createDirectories(external.resolve("plugins").resolve(id)).resolve("plugin.yml"),
                descriptor);
    }

    private static OperationException refusal(Runnable call) {
        OperationException refused = catchThrowableOfType(OperationException.class, call::run);
        assertThat(refused).as("refused").isNotNull();
        return refused;
    }

    // ---- a plugin already removed, still running -----------------------------------------------------------

    @Test
    void aRemovedPluginThatStillRunsAnswersTheSameInBothModesAndIsRemovedAndLoggedOnce() {
        PluginOperations.PluginView removed = ops.uninstall(caller, "runner", Mode.APPLY);
        assertThat(removed.applied()).isTrue();
        assertThat(external.resolve("plugins/runner")).doesNotExist();
        verify(activity).record(eq("root"), eq("plugin.uninstalled"), any());

        PluginOperations.PluginView now = ops.get(caller, "runner");
        assertThat(now.present()).isFalse();
        assertThat(now.enabled()).isFalse();
        assertThat(now.loaded()).isTrue();
        assertThat(now.applied()).isFalse();

        for (Mode mode : Mode.values()) {
            PluginOperations.PluginView again = ops.uninstall(caller, "runner", mode);
            assertThat(again.present()).isFalse();
            assertThat(again.applied()).isEqualTo(mode.applies());
            for (boolean enabled : new boolean[] {true, false}) {
                OperationException gone = refusal(() -> ops.setEnabled(caller, "runner", enabled, mode));
                assertThat(gone.code()).isEqualTo("plugin.not-found");
                assertThat(gone.kind()).isEqualTo(Kind.NOT_FOUND);
            }
        }
        verifyNoMoreInteractions(activity); // still the one line
    }

    @Test
    void aDryRunSaysItWasNotApplied() {
        assertThat(ops.setEnabled(caller, "idle", false, Mode.DRY_RUN).applied()).isFalse();
        assertThat(ops.uninstall(caller, "idle", Mode.DRY_RUN).applied()).isFalse();
        assertThat(ops.setEnabled(caller, "idle", false, Mode.APPLY))
                .returns(true, PluginOperations.PluginView::applied)
                .returns(false, PluginOperations.PluginView::enabled)
                .returns(true, PluginOperations.PluginView::present);
    }

    // ---- retry ---------------------------------------------------------------------------------------------

    @Test
    void retryClearsTheMarkerOfADisabledPluginToo() throws IOException {
        Path marker = Files.createDirectories(external.resolve("plugin-quarantine")).resolve("idle.yml");
        Files.writeString(marker, "id: idle\nversion: 1.0.0\nsha256: ''\nreason: boom\nat: now\n");
        ops.setEnabled(caller, "idle", false, Mode.APPLY);

        assertThat(ops.get(caller, "idle").quarantined()).isTrue();
        assertThat(ops.retry(caller, "idle", Mode.DRY_RUN).quarantined()).isTrue();
        assertThat(marker).exists();
        assertThat(ops.retry(caller, "idle", Mode.APPLY).quarantined()).isTrue();
        assertThat(marker).doesNotExist();
        verify(activity).record(eq("root"), eq("plugin.retried"), any());
        assertThat(ops.retry(caller, "idle", Mode.APPLY).quarantined()).isFalse();
        verify(activity, times(1)).record(eq("root"), eq("plugin.retried"), any());
    }

    // ---- an install on its way -----------------------------------------------------------------------------

    @Test
    void aPluginWithAnInstallQueuedOrRunningIsLeftAloneUntilTheJobEnds() throws IOException {
        AtomicBoolean pending = new AtomicBoolean(true);
        ops.installQueued("idle", "j_1", pending::get);
        for (Mode mode : Mode.values()) {
            for (Consumer<Mode> change : List.<Consumer<Mode>>of(m -> ops.setEnabled(caller, "idle", true, m),
                    m -> ops.setEnabled(caller, "idle", false, m), m -> ops.retry(caller, "idle", m),
                    m -> ops.uninstall(caller, "idle", m))) {
                OperationException refused = refusal(() -> change.accept(mode));
                assertThat(refused.code()).isEqualTo("plugin.install-pending");
                assertThat(refused.kind()).isEqualTo(Kind.CONFLICT);
                assertThat(refused.extra()).isEqualTo(Map.of("jobs", List.of("j_1")));
            }
        }
        // An upload on the console too: its id is known once the archive is read, and nothing is swapped.
        byte[] upload = zip("id: idle\nversion: 3.0.0\n");
        for (Mode mode : Mode.values()) {
            OperationException refused = refusal(() -> ops.install(caller, new ByteArrayInputStream(upload), mode));
            assertThat(refused.code()).isEqualTo("plugin.install-pending");
            assertThat(refused.consoleKey()).isEqualTo("op.plugins.error.installPending");
        }
        assertThat(ops.get(caller, "idle").version()).isEqualTo("1.0.0");
        assertThat(external.resolve("plugins/.installing")).doesNotExist();
        verifyNoInteractions(activity);
        ops.setEnabled(caller, "runner", false, Mode.APPLY); // another plugin is not held up
        // The job's own install is the pending one, and runs.
        Path archive = Files.write(external.resolve("upload.zip"), zip("id: idle\nversion: 2.0.0\n"));
        assertThat(ops.install(caller, archive, Mode.APPLY).version()).isEqualTo("2.0.0");
        pending.set(false);
        assertThat(ops.install(caller, new ByteArrayInputStream(upload), Mode.APPLY).version()).isEqualTo("3.0.0");
        assertThat(ops.setEnabled(caller, "idle", false, Mode.APPLY).enabled()).isFalse();
    }

    // ---- install -------------------------------------------------------------------------------------------

    @Test
    void anInstallSaysWhetherTheNextStartLoadsIt() throws IOException {
        byte[] upgrade = zip("id: idle\nversion: 2.0.0\n");
        assertThat(ops.install(caller, new ByteArrayInputStream(upgrade), Mode.DRY_RUN).enabled()).isTrue();
        ops.setEnabled(caller, "idle", false, Mode.APPLY);
        assertThat(ops.install(caller, new ByteArrayInputStream(upgrade), Mode.DRY_RUN))
                .isEqualTo(new PluginOperations.Installed("idle", "2.0.0", false, false));
        assertThat(ops.install(caller, new ByteArrayInputStream(upgrade), Mode.APPLY))
                .isEqualTo(new PluginOperations.Installed("idle", "2.0.0", false, true));
        assertThat(ops.get(caller, "idle").enabled()).isFalse();
    }

    @Test
    void aBadArchiveIsInvalidAndAServerThatCannotWriteIsUnavailable() throws IOException {
        OperationException invalid = refusal(() -> ops.install(caller, new ByteArrayInputStream(new byte[] {1, 2}),
                Mode.APPLY));
        assertThat(invalid.code()).isEqualTo("plugin.invalid");
        byte[] corrupt = zip("id: x\nversion: 1.0.0\n# " + "padding ".repeat(200));
        corrupt[45] ^= 0x55; // inside the compressed data
        assertThat(refusal(() -> ops.install(caller, new ByteArrayInputStream(corrupt), Mode.APPLY)).code())
                .isEqualTo("plugin.invalid");

        UncheckedIOException disk = new UncheckedIOException("creating a temp dir", new IOException("No space left"));
        doThrow(disk).when(service).install(any(), any());
        OperationException failed = refusal(() -> ops.install(caller, new ByteArrayInputStream(
                zip("id: x\nversion: 1.0.0\n")), Mode.APPLY));
        assertThat(failed.code()).isEqualTo("plugin.write-failed");
        assertThat(failed.kind()).isEqualTo(Kind.UNAVAILABLE);
        verifyNoInteractions(activity);
    }

    @Test
    void aChangeTheServerCannotWriteIsRefusedWithoutThePathAndNotLogged() {
        UncheckedIOException denied = new UncheckedIOException("writing /srv/secret/plugin.yml",
                new AccessDeniedException("/srv/secret/plugin.yml"));
        doThrow(denied).when(service).setEnabled(any(), eq(false));
        doThrow(denied).when(service).uninstall(any());
        doThrow(denied).when(service).retry(any());
        for (Runnable change : List.<Runnable>of(() -> ops.setEnabled(caller, "idle", false, Mode.APPLY),
                () -> ops.uninstall(caller, "idle", Mode.APPLY), () -> ops.retry(caller, "idle", Mode.APPLY))) {
            assertThatThrownBy(change::run).isInstanceOf(OperationException.class).hasCause(denied)
                    .hasFieldOrPropertyWithValue("code", "plugin.write-failed")
                    .hasMessageNotContaining("/srv/");
        }
        verifyNoInteractions(activity);
    }

    private static byte[] zip(String descriptor) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            zip.putNextEntry(new ZipEntry("plugin.yml"));
            zip.write(descriptor.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }
}
