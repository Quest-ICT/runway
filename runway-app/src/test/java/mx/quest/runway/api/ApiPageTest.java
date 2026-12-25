package mx.quest.runway.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Pages of a list: the limits, and cursors that hold while the list changes. */
class ApiPageTest {

    private static ApiPage<String> after(List<String> all, String cursor) {
        return ApiPage.after(all, Function.identity(), 2, cursor);
    }

    @Test
    void aCursorInIdOrderSurvivesItemsComingAndGoing() {
        ApiPage<String> first = after(List.of("b", "d", "f", "h"), null);
        assertThat(first.items()).containsExactly("b", "d");
        // The cursor's own item is gone, one came before it and one after it.
        ApiPage<String> second = after(List.of("a", "b", "e", "f", "h"), first.next());
        assertThat(second.items()).containsExactly("e", "f");
        ApiPage<String> last = after(List.of("a", "b", "e", "f", "h"), second.next());
        assertThat(last.items()).containsExactly("h");
        assertThat(last.next()).isNull();
        assertThat(after(List.of("a"), "z").items()).isEmpty();
    }

    @Test
    void aLimitOutOfRangeIsRefusedEitherWay() {
        for (int limit : new int[] {0, ApiPage.MAX_LIMIT + 1}) {
            assertThatThrownBy(() -> ApiPage.after(List.of("a"), Function.identity(), limit, null))
                    .hasFieldOrPropertyWithValue("code", "request.invalid-parameter");
            assertThatThrownBy(() -> ApiPage.of(List.of("a"), Function.identity(), limit, null))
                    .hasFieldOrPropertyWithValue("code", "request.invalid-parameter");
        }
    }

    @Test
    void theLastPageSaysNextIsNullAsTheDescriptionDoes() throws Exception {
        assertThat(JsonMapper.builder().build().writeValueAsString(after(List.of("a"), null)))
                .isEqualTo("{\"items\":[\"a\"],\"next\":null}");
    }
}
