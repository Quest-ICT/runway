package mx.quest.runway.ops.content;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import mx.quest.runway.content.ContentChangedEvent;
import mx.quest.runway.content.PagesContentSource;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.page.FragmentTemplates;
import mx.quest.runway.page.MasterTemplates;
import mx.quest.runway.page.PageStore;
import mx.quest.runway.web.TemplateCacheService;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

/** Who hears of a fragment's change: search and plugins, once it is made, and nobody when nothing was. */
class FragmentOperationsTest {

    @TempDir
    Path external;
    private final List<Object> heard = new ArrayList<>();
    private final Caller caller = mock(Caller.Person.class);
    private StorageLayout layout;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        layout = StorageLayout.from(props);
    }

    private FragmentOperations operations(ApplicationEventPublisher events) {
        return new FragmentOperations(mock(OperationGuard.class),
                new FragmentTemplates(layout, mock(TemplateCacheService.class)), mock(MasterTemplates.class),
                mock(PageStore.class), mock(SiteLogService.class), events);
    }

    @Test
    void everyChangeOfAFragmentIsAnnouncedAndNothingElse() {
        FragmentOperations operations = operations(heard::add);
        operations.create(caller, "acme", "_hours", "a", null, Mode.DRY_RUN);
        operations.createErrorPage(caller, "acme", "404", Mode.APPLY);
        assertThat(heard).isEmpty();
        operations.create(caller, "acme", "_hours", "a", null, Mode.APPLY);
        operations.edit(caller, "acme", "_hours", Patch.of("b"), Patch.keep(), null, Mode.APPLY);
        operations.reload(caller, "acme", "_hours");
        operations.delete(caller, "acme", "_hours", Mode.DRY_RUN);
        operations.delete(caller, "acme", "_hours", Mode.APPLY);
        assertThat(heard).hasSize(4).containsOnly(new ContentChangedEvent("acme", PagesContentSource.KEY, null));
    }

    @Test
    void aListenerThatFailsDoesNotUndoTheAnswer() {
        ApplicationEventPublisher broken = mock(ApplicationEventPublisher.class);
        doThrow(new IllegalStateException("listener")).when(broken).publishEvent(any(Object.class));
        assertThat(operations(broken).create(caller, "acme", "_hours", "a", null, Mode.APPLY).html()).isEqualTo("a");
    }
}
