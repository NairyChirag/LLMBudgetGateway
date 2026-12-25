package dev.budgetgateway.fake;

/**
 * How the fake provider answers. Send it as JSON to {@code POST /control}; missing fields use the defaults.
 *
 * @param mode             what to do with each call
 * @param status           the status returned for ERROR and for the first {@code failFirst} calls
 * @param failFirst        fail this many calls with {@code status}, then follow {@code mode}
 * @param delayMs          wait before the first byte
 * @param chunks           number of text chunks in a streamed answer
 * @param chunkDelayMs     wait before each chunk
 * @param cutAfterChunks   with CUT, drop the connection after this many chunks
 * @param reportUsage      whether to include token usage
 */
public record Behaviour(Mode mode, Integer status, Integer failFirst, Integer delayMs, Integer chunks,
                        Integer chunkDelayMs, Integer cutAfterChunks, Integer promptTokens,
                        Integer completionTokens, Boolean reportUsage) {

    public enum Mode {
        /** Answer normally. */
        OK,
        /** Return {@code status}. */
        ERROR,
        /** Accept the request and never answer. */
        HANG,
        /** Drop the connection part-way through the answer. */
        CUT,
        /** Keep every call waiting until {@code POST /control/release}. */
        GATE
    }

    public Behaviour {
        mode = mode == null ? Mode.OK : mode;
        status = status == null ? 500 : status;
        failFirst = failFirst == null ? 0 : failFirst;
        delayMs = delayMs == null ? 0 : delayMs;
        chunks = chunks == null ? 5 : chunks;
        chunkDelayMs = chunkDelayMs == null ? 0 : chunkDelayMs;
        cutAfterChunks = cutAfterChunks == null ? 2 : cutAfterChunks;
        promptTokens = promptTokens == null ? 10 : promptTokens;
        completionTokens = completionTokens == null ? 5 : completionTokens;
        reportUsage = reportUsage == null || reportUsage;
    }

    public static Behaviour of(Mode mode) {
        return new Behaviour(mode, null, null, null, null, null, null, null, null, null);
    }

    public static Behaviour error(int status) {
        return new Behaviour(Mode.ERROR, status, null, null, null, null, null, null, null, null);
    }

    public static Behaviour failFirst(int calls, int status) {
        return new Behaviour(Mode.OK, status, calls, null, null, null, null, null, null, null);
    }

    public static Behaviour cutAfter(int chunks) {
        return new Behaviour(Mode.CUT, null, null, null, chunks + 5, null, chunks, null, null, null);
    }

    public static Behaviour slowStream(int chunks, int chunkDelayMs) {
        return new Behaviour(Mode.OK, null, null, null, chunks, chunkDelayMs, null, null, null, null);
    }
}
