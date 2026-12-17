package mx.quest.runway.api.upload;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Byte ranges as {@code first-last} strings: merging a received chunk, and what is still missing. */
final class Ranges {

    private Ranges() {
    }

    /** {@code ranges} with {@code first..last} added, merged and sorted. */
    static List<String> add(List<String> ranges, long first, long last) {
        List<long[]> all = new ArrayList<>(parse(ranges));
        all.add(new long[] {first, last});
        all.sort(Comparator.comparingLong(r -> r[0]));
        List<long[]> merged = new ArrayList<>();
        for (long[] r : all) {
            if (!merged.isEmpty() && r[0] <= merged.getLast()[1] + 1) {
                merged.getLast()[1] = Math.max(merged.getLast()[1], r[1]);
            } else {
                merged.add(new long[] {r[0], r[1]});
            }
        }
        return merged.stream().map(r -> r[0] + "-" + r[1]).toList();
    }

    /** The ranges of {@code 0..size-1} not covered by {@code ranges}. */
    static List<String> missing(List<String> ranges, long size) {
        List<String> gaps = new ArrayList<>();
        long next = 0;
        for (long[] r : parse(ranges)) {
            if (r[0] > next) {
                gaps.add(next + "-" + (r[0] - 1));
            }
            next = Math.max(next, r[1] + 1);
        }
        if (next < size) {
            gaps.add(next + "-" + (size - 1));
        }
        return gaps;
    }

    private static List<long[]> parse(List<String> ranges) {
        List<long[]> parsed = new ArrayList<>();
        for (String range : ranges) {
            int dash = range.indexOf('-');
            parsed.add(new long[] {Long.parseLong(range.substring(0, dash)),
                Long.parseLong(range.substring(dash + 1))});
        }
        parsed.sort(Comparator.comparingLong(r -> r[0]));
        return parsed;
    }
}
