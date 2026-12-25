package dev.budgetgateway.provider;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** A provider's open event stream. Closing it, or reaching the deadline, drops the connection. */
public final class ProviderStream implements AutoCloseable {
    private final InputStream in;
    private final BufferedReader reader;
    private final long start;
    private final Future<?> alarm;
    private volatile boolean timedOut;

    ProviderStream(InputStream in, long start, Duration deadline, ScheduledExecutorService timer) {
        this.in = in;
        this.reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.start = start;
        this.alarm = timer.schedule(() -> {
            timedOut = true;
            drop();
        }, start + deadline.toNanos() - System.nanoTime(), TimeUnit.NANOSECONDS);
    }

    /** @return the next event without its closing blank line, or null at the end of the stream */
    public String nextEvent() throws IOException {
        var event = new StringBuilder();
        while (true) {
            String line = reader.readLine();
            if (timedOut) {
                throw new IOException("deadline reached");
            }
            if (line == null) {
                return null;
            }
            if (!line.isEmpty()) {
                event.append(line).append('\n');
            } else if (!event.isEmpty()) {
                return event.toString();
            }
        }
    }

    public boolean timedOut() {
        return timedOut;
    }

    public Duration elapsed() {
        return Duration.ofNanos(System.nanoTime() - start);
    }

    @Override
    public void close() {
        alarm.cancel(false);
        drop();
    }

    /** Closes the raw stream: closing the reader would wait for a read that is in progress. */
    private void drop() {
        try {
            in.close();
        } catch (IOException e) {
            // Already gone.
        }
    }
}
