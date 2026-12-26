package com.mystipixel.econguard.data;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mystipixel.econguard.api.MoneyEvent;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Ledger rows that could not reach the database, kept in a JSON-lines file in the data folder until it is
 * back: the rows still queued at shutdown, and the overflow of a long outage. Each line keeps the time the
 * row was recorded, so history stays in order when the rows are written later.
 */
final class PendingRows {

    static final String FILE_NAME = "pending-ledger.jsonl";

    /** A row read back from the file. */
    record Entry(MoneyEvent event, long time, int attempts, String kind) {
    }

    private final Path file;

    PendingRows(Path dataFolder) {
        this.file = dataFolder.resolve(FILE_NAME);
    }

    Path file() {
        return file;
    }

    boolean exists() {
        return Files.isRegularFile(file);
    }

    /**
     * Adds rows to the end of the file, creating it if needed, in one write that is synced to disk. If the
     * write fails the file is cut back to its old length, so no row ends up both in the file and with the caller.
     */
    void append(Collection<Entry> rows) throws IOException {
        if (rows.isEmpty()) {
            return;
        }
        Files.createDirectories(file.getParent());
        StringBuilder text = new StringBuilder();
        for (Entry row : rows) {
            text.append(encode(row)).append('\n');
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.READ)) {
            long before = channel.size();
            if (before > 0) {
                // a line cut off by a crash would swallow the first new row
                ByteBuffer last = ByteBuffer.allocate(1);
                channel.read(last, before - 1);
                if (last.get(0) != '\n') {
                    text.insert(0, '\n');
                }
            }
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(CharBuffer.wrap(text));
            try {
                channel.position(before);
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            } catch (IOException failed) {
                try {
                    channel.truncate(before);
                } catch (IOException ignored) {
                    // the caller still has the rows; a partial tail is a cut-off line the reader skips
                }
                throw failed;
            }
        }
    }

    /**
     * Reads up to {@code limit} rows from the start of the file and removes them from it; the file is deleted
     * once it is empty. A line that cannot be read (a cut-off last line after a crash) is counted in
     * {@code unreadable} and skipped.
     */
    List<Entry> take(int limit, int[] unreadable) throws IOException {
        List<Entry> rows = new ArrayList<>();
        if (!exists()) {
            return rows;
        }
        int bad = 0;
        Path rest = file.resolveSibling(FILE_NAME + ".rest");
        boolean more = false;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while (rows.size() < limit && (line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    rows.add(decode(line));
                } catch (RuntimeException malformed) {
                    bad++;
                }
            }
            if ((line = reader.readLine()) != null) {
                more = true;
                try (BufferedWriter writer = Files.newBufferedWriter(rest, StandardCharsets.UTF_8)) {
                    do {
                        writer.write(line);
                        writer.newLine();
                    } while ((line = reader.readLine()) != null);
                }
            }
        }
        if (more) {
            Files.move(rest, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.delete(file);
        }
        if (unreadable != null && unreadable.length > 0) {
            unreadable[0] = bad;
        }
        return rows;
    }

    static String encode(Entry row) {
        MoneyEvent event = row.event();
        JsonObject json = new JsonObject();
        json.addProperty("time", row.time());
        json.addProperty("attempts", row.attempts());
        json.addProperty("kind", row.kind());
        json.addProperty("player", event.player().toString());
        json.addProperty("playerName", event.playerName());
        json.addProperty("source", event.source());
        json.addProperty("action", event.action());
        json.addProperty("amount", event.amount());
        json.addProperty("incoming", event.incoming());
        json.addProperty("counterparty", event.counterparty() == null ? null : event.counterparty().toString());
        json.addProperty("counterpartyName", event.counterpartyName());
        json.addProperty("item", event.item());
        // JSON has no NaN; a missing balance is written as null
        json.addProperty("balanceAfter", Double.isFinite(event.balanceAfter()) ? event.balanceAfter() : null);
        json.addProperty("note", event.note());
        if (event.profile() != null) {
            json.addProperty("profile", event.profile());
        }
        if (event.counterpartyProfile() != null) {
            json.addProperty("counterpartyProfile", event.counterpartyProfile());
        }
        return json.toString();
    }

    static Entry decode(String line) {
        JsonObject json = JsonParser.parseString(line).getAsJsonObject();
        String counterparty = string(json, "counterparty");
        JsonElement balance = json.get("balanceAfter");
        MoneyEvent event = new MoneyEvent(
                UUID.fromString(json.get("player").getAsString()),
                string(json, "playerName"),
                string(json, "source"),
                string(json, "action"),
                json.get("amount").getAsDouble(),
                json.get("incoming").getAsBoolean(),
                counterparty == null ? null : UUID.fromString(counterparty),
                string(json, "counterpartyName"),
                string(json, "item"),
                balance == null || balance.isJsonNull() ? Double.NaN : balance.getAsDouble(),
                string(json, "note"),
                string(json, "profile"),
                string(json, "counterpartyProfile"));
        String kind = string(json, "kind");
        return new Entry(event, json.get("time").getAsLong(), json.has("attempts") ? json.get("attempts").getAsInt() : 0,
                Ledger.ITEMS.equals(kind) ? Ledger.ITEMS : Ledger.MONEY);
    }

    private static String string(JsonObject json, String key) {
        JsonElement value = json.get(key);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }
}
