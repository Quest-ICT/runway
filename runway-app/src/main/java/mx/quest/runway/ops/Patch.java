package mx.quest.runway.ops;

/**
 * One field of a partial change: unset (keep the current value), or set to a value that may be {@code null}. An
 * operation that takes a partial change reads each field as one of these, so "absent" and "set to null" never blur;
 * what {@code null} means (clear, default, keep a secret) is the operation's to document per field.
 *
 * @param set   whether the change names this field
 * @param value the new value when set
 */
public record Patch<T>(boolean set, T value) {
    private static final Patch<?> KEEP = new Patch<>(false, null);

    /** The field is not part of the change. */
    @SuppressWarnings("unchecked")
    public static <T> Patch<T> keep() {
        return (Patch<T>) KEEP;
    }

    /** The field is set to {@code value}, which may be {@code null}. */
    public static <T> Patch<T> of(T value) {
        return new Patch<>(true, value);
    }

    /** The new value when set, else {@code current}. */
    public T or(T current) {
        return set ? value : current;
    }
}
