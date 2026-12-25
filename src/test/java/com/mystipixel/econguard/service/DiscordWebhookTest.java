package com.mystipixel.econguard.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordWebhookTest {

    private static final String URL = "https://discord.example/api/webhooks/1/secret";

    private final List<String> posted = Collections.synchronizedList(new ArrayList<>());
    private final List<Long> pauses = Collections.synchronizedList(new ArrayList<>());
    private final List<String> logged = Collections.synchronizedList(new ArrayList<>());
    private final Deque<DiscordWebhook.Answer> answers = new ArrayDeque<>();
    private String url = URL;
    private DiscordWebhook webhook;

    @AfterEach
    void close() {
        if (webhook != null) {
            webhook.close();
        }
    }

    private DiscordWebhook open(DiscordWebhook.Sender sender) {
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        webhook = new DiscordWebhook("alerts", () -> url, logger, sender) {
            @Override
            void pause(long millis) {
                pauses.add(millis);
            }
        };
        return webhook;
    }

    private DiscordWebhook answering() {
        return open((target, json) -> {
            posted.add(json);
            synchronized (answers) {
                return answers.isEmpty() ? new DiscordWebhook.Answer(204, null) : answers.poll();
            }
        });
    }

    private void await(java.util.function.BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 500 && !done.getAsBoolean(); i++) {
            Thread.sleep(10);
        }
        assertTrue(done.getAsBoolean());
    }

    @Test
    void aLineIsPostedWithoutPingingAnybody() throws Exception {
        answering().send("[EconGuard] @everyone said \"hi\"");
        await(() -> posted.size() == 1);
        assertEquals("{\"content\":\"[EconGuard] @everyone said \\\"hi\\\"\",\"allowed_mentions\":{\"parse\":[]}}",
                posted.get(0));
    }

    @Test
    void linesArrivingDuringAPostGoOutTogetherAndTheOverflowIsCounted() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        open((target, json) -> {
            posted.add(json);
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new DiscordWebhook.Answer(204, null);
        }).send("first");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        for (int i = 0; i < DiscordWebhook.MAX_WAITING + 7; i++) {
            webhook.send("n" + i);
        }
        release.countDown();
        await(() -> posted.size() == 2);
        assertTrue(posted.get(1).contains("n0\\nn1\\n"));
        assertTrue(posted.get(1).contains("n199\\n(7 more, see the console)"), posted.get(1));
    }

    @Test
    void theWaitDiscordAsksForIsKept() throws Exception {
        answers.add(new DiscordWebhook.Answer(429, "1.5"));
        answering().send("line");
        await(() -> posted.size() == 2);
        assertEquals(List.of(1500L), pauses);
        assertTrue(logged.isEmpty());
    }

    @Test
    void aDeletedWebhookIsNotTriedAgainAndTheUrlStaysOutOfTheLog() throws Exception {
        answers.add(new DiscordWebhook.Answer(404, null));
        answering().send("line");
        await(() -> logged.size() == 1);
        assertEquals(1, posted.size());
        assertEquals("Could not send to the Discord webhook for alerts: Discord answered 404.", logged.get(0));

        open((target, json) -> {
            throw new java.io.IOException("failed for " + target);
        }).send("line");
        await(() -> logged.size() == 2);
        assertFalse(logged.get(1).contains("secret"), logged.get(1));
        assertEquals(2, pauses.size(), "a network error is tried three times");
    }

    @Test
    void nothingIsQueuedWithoutAUrl() {
        url = " ";
        answering().send("line");
        assertTrue(posted.isEmpty());
        assertEquals(5_000, DiscordWebhook.retryAfter(null));
        assertEquals(60_000, DiscordWebhook.retryAfter("86400"));
    }

    @Test
    void anOverlongLineIsCut() throws Exception {
        answering().send("x".repeat(5000));
        await(() -> posted.size() == 1);
        assertTrue(posted.get(0).length() < 2000);
    }
}
