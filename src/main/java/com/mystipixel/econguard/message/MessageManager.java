package com.mystipixel.econguard.message;

import com.mystipixel.econguard.util.Text;
import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.ConfigFile;
import com.mystipixel.royalcommon.config.Yaml;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Player-facing text from {@code messages.yml}. The jar's copy backs every missing key; blank text
 * silences a chat message.
 */
public final class MessageManager {

    private final ConfigFile file;
    // the jar's texts, while the server's file has not parsed since the start
    private final YamlConfiguration bundled;

    public MessageManager(JavaPlugin plugin) {
        this.file = ConfigFile.of(plugin, "messages.yml").build();
        YamlConfiguration fallback = null;
        try {
            file.load();
        } catch (BadYamlException broken) {
            // unlike config.yml, no reason to stop: the audit runs on the default texts
            plugin.getLogger().severe(broken.getMessage() + ". The default texts are used until it is fixed.");
            fallback = shipped(plugin);
        }
        this.bundled = fallback;
    }

    /** The file behind the texts, for the reload command. */
    public ConfigFile file() {
        return file;
    }

    private YamlConfiguration messages() {
        YamlConfiguration current = file.yaml();
        return bundled != null && current.getKeys(false).isEmpty() ? bundled : current;
    }

    private static YamlConfiguration shipped(JavaPlugin plugin) {
        try (InputStream in = plugin.getResource("messages.yml")) {
            return in == null ? new YamlConfiguration()
                    : Yaml.parse(new InputStreamReader(in, StandardCharsets.UTF_8), "messages.yml (in the jar)");
        } catch (IOException | BadYamlException exception) {
            throw new IllegalStateException("messages.yml in the jar cannot be read", exception);
        }
    }

    /** One line, with {@code %name%} placeholders given as alternating name/value pairs (names without %). */
    public String get(String key, String... replacements) {
        return fill(messages().getString(key), replacements);
    }

    public List<String> list(String key, String... replacements) {
        List<String> out = new ArrayList<>();
        for (String line : messages().getStringList(key)) {
            out.add(fill(line, replacements));
        }
        return out;
    }

    public void send(CommandSender target, String key, String... replacements) {
        String raw = get(key, replacements);
        if (!raw.isBlank()) {
            target.sendMessage(Text.color(raw));
        }
    }

    /**
     * Like {@link #send}, with {@code prefix} put in front. A separate key, so a messages.yml written
     * before the prefix existed still gets it from the jar's defaults.
     */
    public void sendPrefixed(CommandSender target, String prefix, String key, String... replacements) {
        String raw = get(key, replacements);
        if (!raw.isBlank()) {
            target.sendMessage(Text.color(prefix + raw));
        }
    }

    public void sendList(CommandSender target, String key, String... replacements) {
        for (String line : list(key, replacements)) {
            target.sendMessage(Text.color(line));
        }
    }

    // one pass, so a value that itself contains %name% is never expanded again
    static String fill(String raw, String... replacements) {
        if (raw == null) {
            return "";
        }
        if (replacements.length == 0) {
            return raw;
        }
        StringBuilder out = new StringBuilder(raw.length() + 16);
        int i = 0;
        while (true) {
            int start = raw.indexOf('%', i);
            int end = start < 0 ? -1 : raw.indexOf('%', start + 1);
            if (end < 0) {
                break;
            }
            int index = indexOf(raw.substring(start + 1, end), replacements);
            if (index < 0) {
                out.append(raw, i, end);
                i = end;
            } else {
                out.append(raw, i, start).append(replacements[index + 1]);
                i = end + 1;
            }
        }
        return out.append(raw, i, raw.length()).toString();
    }

    private static int indexOf(String name, String... replacements) {
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            if (replacements[i].equals(name)) {
                return i;
            }
        }
        return -1;
    }
}
