package com.mystipixel.econguard.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Posts lines to a Discord webhook from one background thread. Lines that arrive while a post is running
 * go out together in the next one, so a burst of alerts neither starts a thread each nor runs into
 * Discord's rate limit; when it does, the wait Discord asks for is kept.
 */
public class DiscordWebhook {

    /** Sends one JSON body; replaced in tests. */
    @FunctionalInterface
    interface Sender {
        Answer post(String url, String json) throws Exception;
    }

    /** @param retryAfter the Retry-After header in seconds, or null */
    record Answer(int status, String retryAfter) {
    }

    // Discord refuses content over 2000 characters
    static final int MAX_CONTENT = 1900;
    static final int MAX_WAITING = 200;
    private static final int ATTEMPTS = 3;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final long MAX_WAIT_MILLIS = 60_000;

    private final String purpose;
    private final Supplier<String> url;
    private final Logger logger;
    private final Sender sender;
    private final LinkedBlockingDeque<String> waiting = new LinkedBlockingDeque<>(MAX_WAITING);
    private Thread worker;
    private int dropped;
    private volatile boolean closed;

    /** @param purpose what it is for, named in the console when a post fails */
    public DiscordWebhook(String purpose, Supplier<String> url, Logger logger) {
        this(purpose, url, logger, httpSender());
    }

    DiscordWebhook(String purpose, Supplier<String> url, Logger logger, Sender sender) {
        this.purpose = purpose;
        this.url = url;
        this.logger = logger;
        this.sender = sender;
    }

    /** Whether a URL is set. */
    public boolean enabled() {
        String target = url.get();
        return !closed && target != null && !target.isBlank();
    }

    /** Queues text for the webhook. Any thread, never blocks; does nothing while no URL is set. */
    public void send(String text) {
        if (!enabled() || text.isBlank()) {
            return;
        }
        synchronized (this) {
            if (!waiting.offer(fit(text))) {
                dropped++;
                return;
            }
            if (worker == null) {
                worker = new Thread(this::run, "EconGuard-webhook");
                worker.setDaemon(true);
                worker.start();
            }
        }
    }

    /** Stops the thread; what has not been sent is dropped (every alert is in the console as well). */
    public void close() {
        closed = true;
        synchronized (this) {
            if (worker != null) {
                worker.interrupt();
            }
        }
    }

    private void run() {
        try {
            while (!closed) {
                String first = waiting.poll(30, TimeUnit.SECONDS);
                if (first == null) {
                    synchronized (this) {
                        if (waiting.isEmpty()) {
                            worker = null;
                            return;
                        }
                    }
                    continue;
                }
                deliver(batch(first));
            }
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        }
    }

    private String batch(String first) {
        StringBuilder content = new StringBuilder(first);
        String next;
        while ((next = waiting.peek()) != null && content.length() + 1 + next.length() <= MAX_CONTENT) {
            content.append('\n').append(next);
            waiting.poll();
        }
        synchronized (this) {
            if (dropped > 0) {
                content.append("\n(").append(dropped).append(" more, see the console)");
                dropped = 0;
            }
        }
        return content.toString();
    }

    private void deliver(String content) throws InterruptedException {
        String target = url.get();
        if (target == null || target.isBlank()) {
            return;
        }
        String json = json(content);
        String problem = "";
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            long wait = 2_000L * attempt;
            try {
                Answer answer = sender.post(target.trim(), json);
                if (answer.status() < 300) {
                    return;
                }
                problem = "Discord answered " + answer.status();
                if (answer.status() == 429) {
                    wait = retryAfter(answer.retryAfter());
                } else if (answer.status() < 500) {
                    break; // a wrong or deleted webhook: trying again cannot help
                }
            } catch (InterruptedException stopping) {
                throw stopping;
            } catch (Exception exception) {
                // never the message as it is: the URL is a secret, and some errors quote it
                problem = exception.getClass().getSimpleName();
                if (exception instanceof IllegalArgumentException) {
                    problem = "the address is not a valid URL";
                    break;
                }
            }
            if (attempt < ATTEMPTS) {
                pause(wait);
            }
        }
        logger.warning("Could not send to the Discord webhook for " + purpose + ": " + problem + ".");
    }

    // tests: no waiting
    void pause(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    static long retryAfter(String header) {
        try {
            double seconds = Double.parseDouble(header);
            return Math.max(500L, Math.min(MAX_WAIT_MILLIS, (long) (seconds * 1000)));
        } catch (NumberFormatException | NullPointerException unreadable) {
            return 5_000L;
        }
    }

    // names in the text are players' own: allowed_mentions stops one like @everyone from pinging anybody
    static String json(String content) {
        return "{\"content\":\"" + escape(content) + "\",\"allowed_mentions\":{\"parse\":[]}}";
    }

    private static String fit(String text) {
        if (text.length() <= MAX_CONTENT) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(MAX_CONTENT - 2)) ? MAX_CONTENT - 2 : MAX_CONTENT - 1;
        return text.substring(0, end) + "\u2026";
    }

    private static Sender httpSender() {
        return new Sender() {
            private HttpClient client;

            @Override
            public Answer post(String url, String json) throws Exception {
                if (client == null) {
                    client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
                }
                HttpResponse<Void> response = client.send(HttpRequest.newBuilder(URI.create(url))
                        .timeout(TIMEOUT)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build(), HttpResponse.BodyHandlers.discarding());
                return new Answer(response.statusCode(), response.headers().firstValue("Retry-After").orElse(null));
            }
        };
    }

    private static String escape(String value) {
        StringBuilder builder = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> builder.append("\\\\");
                case '"' -> builder.append("\\\"");
                case '\n' -> builder.append("\\n");
                case '\r' -> builder.append("\\r");
                case '\t' -> builder.append("\\t");
                default -> {
                    if (c < 0x20) {
                        builder.append(String.format("\\u%04x", (int) c));
                    } else {
                        builder.append(c);
                    }
                }
            }
        }
        return builder.toString();
    }
}
