package io.github.anshulsonone.subsync.engine;

/** What happened to one webhook event, and why. */
public record Result(Outcome outcome, String reason) {

    public enum Outcome {
        /** Written to the user's subscription record. */
        APPLIED,
        /** Valid, but deliberately not acted on (stale, irrelevant, sandbox, unknown user...). */
        IGNORED,
        /** Already handled: a duplicate delivery. */
        REPEATED,
        /** Not applied; raised for an admin instead. */
        FLAGGED
    }

    public static Result applied(String reason) {
        return new Result(Outcome.APPLIED, reason);
    }

    public static Result ignored(String reason) {
        return new Result(Outcome.IGNORED, reason);
    }

    public static Result repeated() {
        return new Result(Outcome.REPEATED, "Event id already processed: duplicate delivery skipped");
    }

    public static Result flagged(String reason) {
        return new Result(Outcome.FLAGGED, reason);
    }
}
