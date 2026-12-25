package mx.quest.runway.api;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.function.Function;

/**
 * One page of a list: at most {@code limit} items, and a cursor for the next page when
 * there is more.
 *
 * @param items the items of this page
 * @param next  the cursor to pass as {@code ?cursor=} for the next page; {@code null} on the last page
 *
 * <p>No fixed schema name: the generator names each use after its item type ({@code ApiPageSiteView}), so each
 * list documents its own items. A fixed name would make every list share one schema, and one item type.
 */
@Schema(description = "One page of a list. Pass `next` as `?cursor=` to get the following page.")
public record ApiPage<T>(
        @Schema(description = "The items of this page.") List<T> items,
        @Schema(description = "The cursor for the next page; `null` on the last page.", nullable = true)
        String next) {

    /** The default and largest page size. */
    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 500;

    /**
     * The page of {@code all} (in its order) that starts after the item whose id is {@code cursor}.
     *
     * @throws ApiException {@code 400 request.invalid-parameter} for a limit out of range or an unknown cursor
     */
    public static <T> ApiPage<T> of(List<T> all, Function<T, String> id, Integer limit, String cursor) {
        int size = size(limit);
        int start = 0;
        if (cursor != null && !cursor.isBlank()) {
            start = -1;
            for (int i = 0; i < all.size(); i++) {
                if (id.apply(all.get(i)).equals(cursor)) {
                    start = i + 1;
                    break;
                }
            }
            if (start < 0) {
                throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "request.invalid-parameter",
                        "The cursor is unknown or expired. Start again without a cursor.", "cursor",
                        java.util.Map.of());
            }
        }
        return page(all, id, start, size);
    }

    /**
     * The page of {@code all} that starts after {@code cursor} in the order of the ids, by which {@code all} is
     * sorted. For a list whose items come and go: the cursor need not be in it any more, and no item that stays is
     * skipped or repeated.
     *
     * @throws ApiException {@code 400 request.invalid-parameter} for a limit out of range
     */
    public static <T> ApiPage<T> after(List<T> all, Function<T, String> id, Integer limit, String cursor) {
        int size = size(limit);
        int start = 0;
        if (cursor != null && !cursor.isBlank()) {
            while (start < all.size() && id.apply(all.get(start)).compareTo(cursor) <= 0) {
                start++;
            }
        }
        return page(all, id, start, size);
    }

    private static int size(Integer limit) {
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) {
            throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "request.invalid-parameter",
                    "limit is 1 to " + MAX_LIMIT + ".", "limit", java.util.Map.of());
        }
        return size;
    }

    private static <T> ApiPage<T> page(List<T> all, Function<T, String> id, int start, int size) {
        int end = Math.min(all.size(), start + size);
        List<T> items = all.subList(Math.min(start, all.size()), end);
        String next = end < all.size() && !items.isEmpty() ? id.apply(items.getLast()) : null;
        return new ApiPage<>(List.copyOf(items), next);
    }
}
