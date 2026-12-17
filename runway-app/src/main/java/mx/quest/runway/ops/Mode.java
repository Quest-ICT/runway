package mx.quest.runway.ops;

/**
 * Whether an operation acts or only reports what it would do. A dry run performs every
 * check up to the act (permission, validation, target rules) and returns the would-be result. An operation that
 * cannot preview honestly refuses a dry run with {@code operation.no-dry-run}.
 */
public enum Mode {
    /** Check, then act, then write the audit line. */
    APPLY,
    /** Check and report; change nothing and write no audit line. */
    DRY_RUN;

    /** {@link #DRY_RUN} when {@code dryRun} is {@code TRUE}, else {@link #APPLY}. */
    public static Mode of(Boolean dryRun) {
        return Boolean.TRUE.equals(dryRun) ? DRY_RUN : APPLY;
    }

    public boolean applies() {
        return this == APPLY;
    }
}
