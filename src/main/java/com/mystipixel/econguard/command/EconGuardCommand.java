package com.mystipixel.econguard.command;

import com.mystipixel.econguard.EconGuardPlugin;
import com.mystipixel.econguard.api.Flag;
import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.data.FlagState;
import com.mystipixel.econguard.data.Ledger;
import com.mystipixel.econguard.data.LinkedAccounts;
import com.mystipixel.econguard.message.MessageManager;
import com.mystipixel.econguard.service.EconGuardService;
import com.mystipixel.econguard.service.EconomyDigest;
import com.mystipixel.econguard.service.SkyblockProfiles;
import com.mystipixel.econguard.util.Text;
import com.mystipixel.royalcommon.profile.SkyblockProfile;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

public final class EconGuardCommand implements CommandExecutor, TabCompleter {
    private static final int MAX_LIMIT = 50;
    private static final int MAX_DAYS = 365;
    // no player can be called this, unlike "all"
    private static final String EVERYONE = "--all";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM/dd HH:mm").withZone(ZoneId.systemDefault());

    private final EconGuardPlugin plugin;
    private final EconGuardService service;
    private final MessageManager messages;
    private final EconomyDigest digest;
    private final SkyblockProfiles profiles;

    public EconGuardCommand(EconGuardPlugin plugin, EconGuardService service, MessageManager messages,
                            EconomyDigest digest, SkyblockProfiles profiles) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
        this.digest = digest;
        this.profiles = profiles;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("econguard.admin")) {
            messages.send(sender, "no-permission");
            return true;
        }
        if (args.length == 0) {
            usage(sender);
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "flags" -> query(sender, () -> flags(sender, args));
            case "history" -> query(sender, () -> history(sender, args));
            case "pair" -> query(sender, () -> pair(sender, args));
            case "who-paid" -> query(sender, () -> whoPaid(sender, args));
            case "economy" -> query(sender, () -> economy(sender, args));
            case "alts" -> {
                if (sender.hasPermission("econguard.alts")) {
                    query(sender, () -> alts(sender, args));
                } else {
                    messages.send(sender, "no-permission");
                }
            }
            case "stats" -> query(sender, () -> stats(sender));
            case "reload" -> plugin.reload(sender);
            default -> usage(sender);
        }
        return true;
    }

    // Query subcommands do blocking I/O (database, offline player by name), so they run async; Paper's
    // sendMessage is thread-safe. RCON only returns what is sent while the command runs, so for an RCON
    // sender the query runs here instead, or the reply would be lost.
    private void query(CommandSender sender, Runnable task) {
        if (sender instanceof RemoteConsoleCommandSender) {
            task.run();
        } else {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
        }
    }

    // unknown: this server has never seen the account, so an empty answer is most likely a mistyped name
    private record Target(UUID uuid, boolean unknown) {
    }

    // Local answers first. Only a name nobody here has used goes to getOfflinePlayer, which may ask Mojang.
    private Target target(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return new Target(online.getUniqueId(), false);
        }
        if (name.length() == 36) {
            try {
                return new Target(UUID.fromString(name), false);
            } catch (IllegalArgumentException notAnId) {
                // a name after all
            }
        }
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null) {
            return new Target(cached.getUniqueId(), false);
        }
        // a player from another server sharing the ledger
        for (Flag flag : service.getFlags()) {
            if (name.equalsIgnoreCase(flag.playerName())) {
                return new Target(flag.player(), false);
            }
        }
        OfflinePlayer looked = Bukkit.getOfflinePlayer(name);
        return new Target(looked.getUniqueId(), !looked.hasPlayedBefore());
    }

    // null after telling the sender: the limit is not a whole number from 1 to MAX_LIMIT
    private Integer limit(CommandSender sender, String[] args, int index) {
        if (args.length <= index) {
            return 10;
        }
        int limit;
        try {
            limit = Integer.parseInt(args[index]);
        } catch (NumberFormatException ignored) {
            messages.send(sender, "limit-not-number");
            return null;
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            messages.send(sender, "limit-out-of-range", "max", String.valueOf(MAX_LIMIT));
            return null;
        }
        return limit;
    }

    private void flags(CommandSender sender, String[] args) {
        String action = args.length < 2 ? "" : args[1].toLowerCase(Locale.ROOT);
        switch (action) {
            case "clear" -> clear(sender, args);
            case "note" -> note(sender, args);
            case "cleared" -> cleared(sender, args);
            case "mark" -> mark(sender, args);
            default -> openFlags(sender, FlagState.of(action));
        }
    }

    // only: null for every flag
    private void openFlags(CommandSender sender, FlagState only) {
        List<Ledger.NotedFlag> flags = service.ledger().notedFlags();
        if (flags.isEmpty()) {
            messages.send(sender, "flags.empty");
            return;
        }
        if (only != null) {
            flags = flags.stream().filter(flag -> flag.state() == only).toList();
            if (flags.isEmpty()) {
                messages.send(sender, "flags.none-marked", "state", shown(only.id()));
                return;
            }
        }
        messages.send(sender, "flags.header", "count", String.valueOf(flags.size()));
        long now = Instant.now().getEpochSecond();
        for (Ledger.NotedFlag noted : flags) {
            Flag flag = noted.flag();
            long minutesAgo = Math.max(0L, (now - flag.timestamp()) / 60L);
            messages.send(sender, "flags.line", "player", Text.literal(flag.playerName()), "type", Text.literal(flag.type()),
                    "reason", Text.literal(flag.reason()), "minutes", String.valueOf(minutesAgo));
            if (noted.state() != FlagState.OPEN) {
                messages.send(sender, "flags.state-line", "state", shown(noted.state().id()),
                        "staff", noted.stateBy() == null ? "?" : Text.literal(noted.stateBy()),
                        "minutes", String.valueOf(Math.max(0L, (now - noted.stateAt()) / 60L)));
            }
            if (noted.note() != null && !noted.note().isBlank()) {
                messages.send(sender, "flags.note-line", "staff", Text.literal(noted.notedBy()),
                        "note", Text.literal(noted.note()));
            }
        }
    }

    // /econguard flags clear <player> [note] | clear --all [note]
    private void clear(CommandSender sender, String[] args) {
        if (args.length < 3) {
            messages.send(sender, "flags.clear-usage");
            return;
        }
        String note = rest(args, 3);
        if (args[2].equalsIgnoreCase(EVERYONE)) {
            int cleared = service.clearFlags(sender.getName(), note);
            if (cleared < 0) {
                messages.send(sender, "flags.clear-failed");
            } else {
                messages.send(sender, "flags.cleared-all");
            }
            return;
        }
        Target target = target(args[2]);
        if (service.clearFlag(target.uuid(), sender.getName(), note)) {
            messages.send(sender, "flags.cleared-one", "player", Text.literal(args[2]));
        } else if (target.unknown()) {
            messages.send(sender, "unknown-player", "player", Text.literal(args[2]));
        } else {
            messages.send(sender, "flags.not-found", "player", Text.literal(args[2]));
        }
    }

    // /econguard flags mark <player> <open|reviewing|legit|abuse> [note]
    private void mark(CommandSender sender, String[] args) {
        String word = args.length < 4 ? "" : args[3].toLowerCase(Locale.ROOT);
        FlagState state = FlagState.of(word);
        if (state == null && !word.equals(Ledger.LEGIT)) {
            messages.send(sender, "flags.mark-usage");
            return;
        }
        String player = Text.literal(args[2]);
        Target target = target(args[2]);
        String note = rest(args, 4);
        if (state == null) {
            // a false alarm: nothing is left to do, so the flag goes and the outcome is kept with it
            if (service.clearFlag(target.uuid(), sender.getName(), note, Ledger.LEGIT)) {
                messages.send(sender, "flags.marked-legit", "player", player);
            } else {
                messages.send(sender, "flags.not-found", "player", player);
            }
            return;
        }
        List<Ledger.NotedFlag> before = service.ledger().markFlags(target.uuid(), state, sender.getName(), note);
        if (before == null) {
            messages.send(sender, "flags.mark-failed");
            return;
        }
        if (before.isEmpty()) {
            messages.send(sender, "flags.not-found", "player", player);
            return;
        }
        messages.send(sender, "flags.marked", "player", player, "state", shown(state.id()));
        before.stream().filter(flag -> flag.state() == FlagState.REVIEWING && flag.stateBy() != null
                        && !flag.stateBy().equals(sender.getName())).findFirst()
                .ifPresent(flag -> messages.send(sender, "flags.was-reviewing", "staff", Text.literal(flag.stateBy()),
                        "player", player));
    }

    // a state or outcome in the server's own words
    private String shown(String state) {
        return switch (state) {
            case "open" -> messages.get("flags.states.open");
            case "reviewing" -> messages.get("flags.states.reviewing");
            case "abuse" -> messages.get("flags.states.abuse");
            case "legit" -> messages.get("flags.states.legit");
            default -> Text.literal(state);
        };
    }

    private void note(CommandSender sender, String[] args) {
        String note = rest(args, 3);
        if (note == null) {
            messages.send(sender, "flags.note-usage");
            return;
        }
        if (service.ledger().noteFlag(target(args[2]).uuid(), sender.getName(), note)) {
            messages.send(sender, "flags.noted", "player", Text.literal(args[2]));
        } else {
            messages.send(sender, "flags.not-found", "player", Text.literal(args[2]));
        }
    }

    // /econguard flags cleared [player] [limit]
    private void cleared(CommandSender sender, String[] args) {
        boolean everyone = args.length < 3 || isNumber(args[2]) && args.length == 3;
        Integer limit = limit(sender, args, everyone ? 2 : 3);
        if (limit == null) {
            return;
        }
        List<Ledger.ClearedFlag> cleared =
                service.ledger().clearedFlags(everyone ? null : target(args[2]).uuid(), limit);
        if (cleared.isEmpty()) {
            messages.send(sender, "flags.none-cleared");
            return;
        }
        messages.send(sender, "flags.cleared-header", "count", String.valueOf(cleared.size()));
        for (Ledger.ClearedFlag entry : cleared) {
            Flag flag = entry.flag();
            messages.send(sender, "flags.cleared-line",
                    "time", TIME.format(Instant.ofEpochSecond(entry.clearedAt())),
                    "staff", entry.clearedBy() == null ? "?" : Text.literal(entry.clearedBy()),
                    "player", Text.literal(flag.playerName()), "type", Text.literal(flag.type()),
                    "reason", Text.literal(flag.reason()),
                    "raised", TIME.format(Instant.ofEpochSecond(flag.timestamp())),
                    "note", outcome(entry) + (entry.note() == null ? ""
                            : messages.get("flags.cleared-note", "note", Text.literal(entry.note()))));
        }
    }

    private String outcome(Ledger.ClearedFlag entry) {
        if (entry.outcome() == null) {
            return "";
        }
        String outcome = shown(entry.outcome());
        // whoever cleared it is on the line already
        return entry.outcomeBy() == null || entry.outcomeBy().equals(entry.clearedBy())
                ? messages.get("flags.cleared-outcome", "outcome", outcome)
                : messages.get("flags.cleared-outcome-by", "outcome", outcome, "staff", Text.literal(entry.outcomeBy()));
    }

    // null when there is no text
    private static String rest(String[] args, int from) {
        String text = args.length <= from ? "" : String.join(" ", Arrays.copyOfRange(args, from, args.length)).strip();
        return text.isEmpty() ? null : text;
    }

    private static boolean isNumber(String text) {
        return !text.isEmpty() && text.length() < 3 && text.chars().allMatch(Character::isDigit);
    }

    // /econguard who-paid <player> [days]
    private void whoPaid(CommandSender sender, String[] args) {
        if (args.length < 2) {
            messages.send(sender, "who-paid.usage");
            return;
        }
        Integer days = days(sender, args, 2);
        if (days == null) {
            return;
        }
        Target target = target(args[1]);
        List<Ledger.Payer> payers = service.ledger().payers(target.uuid(),
                Instant.now().getEpochSecond() - days * 86_400L, 15);
        if (payers.isEmpty()) {
            if (target.unknown()) {
                messages.send(sender, "unknown-player", "player", Text.literal(args[1]));
            } else {
                messages.send(sender, "who-paid.empty", "player", Text.literal(args[1]), "days", String.valueOf(days));
            }
            return;
        }
        String symbol = plugin.getConfig().getString("currency-symbol", "$");
        messages.send(sender, "who-paid.header", "player", Text.literal(args[1]), "days", String.valueOf(days));
        for (Ledger.Payer payer : payers) {
            messages.send(sender, "who-paid.line",
                    "payer", Text.literal(payer.name() == null ? payer.uuid().toString() : payer.name()),
                    "amount", Text.money(payer.amount(), symbol), "count", String.valueOf(payer.count()));
        }
    }

    private void economy(CommandSender sender, String[] args) {
        Integer days = days(sender, args, 1);
        if (days == null) {
            return;
        }
        for (String line : digest.report(days)) {
            if (!line.isBlank()) {
                sender.sendMessage(Text.color(line));
            }
        }
    }

    // null after telling the sender: not a whole number from 1 to MAX_DAYS
    private Integer days(CommandSender sender, String[] args, int index) {
        if (args.length <= index) {
            return 7;
        }
        try {
            int days = Integer.parseInt(args[index]);
            if (days >= 1 && days <= MAX_DAYS) {
                return days;
            }
        } catch (NumberFormatException notANumber) {
            // told below
        }
        messages.send(sender, "days-out-of-range", "max", String.valueOf(MAX_DAYS));
        return null;
    }

    // /econguard history <player> [limit] [page:] [source:] [since:] [min:] [with:] [profile:], filters in any order
    private void history(CommandSender sender, String[] args) {
        if (args.length < 2) {
            messages.send(sender, "history.usage");
            return;
        }
        int next = 2;
        Integer limit = 10;
        if (args.length > 2 && args[2].indexOf(':') < 0) {
            limit = limit(sender, args, 2);
            next = 3;
        }
        if (limit == null) {
            return;
        }
        HistoryQuery query = HistoryQuery.parse(args, next, Instant.now().getEpochSecond());
        if (query == null) {
            messages.send(sender, "history.usage");
            return;
        }
        Target target = target(args[1]);
        UUID with = query.with() == null ? null : target(query.with()).uuid();
        List<String> onProfiles = null;
        if (query.profile() != null) {
            Map<String, String> names = new TreeMap<>();
            profiles.of(Set.of(target.uuid())).forEach((id, profile) -> names.put(id, profile.name()));
            onProfiles = HistoryQuery.profiles(query.profile(), names);
            if (onProfiles == null) {
                messages.send(sender, "history.no-profile", "player", Text.literal(args[1]),
                        "profile", Text.literal(query.profile()));
                return;
            }
        }
        // one more than shown, to know whether there is another page
        List<Ledger.Row> found = service.ledger().recentRows(target.uuid(), limit + 1,
                query.filter(with, onProfiles, limit));
        if (found.isEmpty()) {
            if (target.unknown()) {
                messages.send(sender, "unknown-player", "player", Text.literal(args[1]));
                return;
            }
            messages.send(sender, "history.empty", "player", Text.literal(args[1]));
            return;
        }
        boolean more = found.size() > limit;
        List<Ledger.Row> history = more ? found.subList(0, limit) : found;
        String symbol = plugin.getConfig().getString("currency-symbol", "$");
        messages.send(sender, "history.header", "player", Text.literal(args[1]), "count", String.valueOf(history.size()));
        Map<String, SkyblockProfile> known = profilesIn(history);
        for (Ledger.Row row : history) {
            MoneyEvent event = row.event();
            // in front of the line, so it also shows with a messages.yml from before profiles
            String start = messages.get("history.time", "time", TIME.format(Instant.ofEpochSecond(row.time())))
                    + (event.profile() == null ? "" : messages.get("history.profile", "profile", shown(event.profile(), known)));
            String direction = event.incoming() ? messages.get("history.incoming") : messages.get("history.outgoing");
            String party = event.hasCounterparty()
                    ? messages.get("history.counterparty", "name", Text.literal(event.counterpartyName())) : "";
            if (event.counterpartyProfile() != null) {
                party += messages.get("history.counterparty-profile", "profile", shown(event.counterpartyProfile(), known));
            }
            String item = event.item() == null ? "" : messages.get("history.item", "item", Text.literal(event.item()));
            if (row.items()) {
                // items changed hands: there is no money amount to show
                messages.sendPrefixed(sender, start,
                        "history.items-line",
                        "direction", direction, "value", worth(row, symbol), "source", Text.literal(event.source()),
                        "counterparty", party, "item", item);
                continue;
            }
            messages.sendPrefixed(sender, start,
                    "history.line",
                    "direction", direction, "amount", Text.money(event.amount(), symbol),
                    "source", Text.literal(event.source()), "action", Text.literal(event.action()), "counterparty", party, "item", item);
        }
        if (more) {
            messages.send(sender, "history.more", "player", Text.literal(args[1]), "limit", String.valueOf(limit),
                    "page", String.valueOf(query.page() + 1), "filters", Text.literal(query.text()));
        }
    }

    // the profiles named in these rows, read only when there are any
    private Map<String, SkyblockProfile> profilesIn(List<Ledger.Row> rows) {
        Set<UUID> players = new HashSet<>();
        for (Ledger.Row row : rows) {
            if (row.event().profile() != null) {
                players.add(row.event().player());
            }
            if (row.event().counterpartyProfile() != null && row.event().hasCounterparty()) {
                players.add(row.event().counterparty());
            }
        }
        return players.isEmpty() ? Map.of() : profiles.of(players);
    }

    // the name, or the start of the id for a profile that is gone or cannot be read
    private static String shown(String id, Map<String, SkyblockProfile> known) {
        SkyblockProfile profile = known.get(id);
        if (profile == null) {
            return Text.literal(id.length() > 8 ? id.substring(0, 8) : id);
        }
        return Text.literal(profile.name() + (profile.ironman() ? " (ironman)" : ""));
    }

    // /econguard pair <a> <b> [limit]: what each received from the other in total, then recent transfers
    private void pair(CommandSender sender, String[] args) {
        if (args.length < 3) {
            messages.send(sender, "pair.usage");
            return;
        }
        Target a = target(args[1]);
        Target b = target(args[2]);
        Integer limit = limit(sender, args, 3);
        if (limit == null) {
            return;
        }
        Map<UUID, double[]> totals = service.pairTotals(a.uuid(), b.uuid());
        List<Ledger.Row> rows = service.pairRecentRows(a.uuid(), b.uuid(), limit);
        if (totals.isEmpty() && rows.isEmpty()) {
            if (a.unknown() || b.unknown()) {
                messages.send(sender, "unknown-player", "player", Text.literal(a.unknown() ? args[1] : args[2]));
                return;
            }
            messages.send(sender, "pair.empty", "first", Text.literal(args[1]), "second", Text.literal(args[2]));
            return;
        }
        String symbol = plugin.getConfig().getString("currency-symbol", "$");
        messages.send(sender, "pair.header", "first", Text.literal(args[1]), "second", Text.literal(args[2]));
        sendTotal(sender, args[1], totals.get(a.uuid()), symbol);
        sendTotal(sender, args[2], totals.get(b.uuid()), symbol);
        for (Ledger.Row row : rows) {
            MoneyEvent event = row.event();
            String direction = event.incoming() ? messages.get("pair.incoming") : messages.get("pair.outgoing");
            String item = event.item() == null ? "" : messages.get("pair.item", "item", Text.literal(event.item()));
            if (row.items()) {
                messages.sendPrefixed(sender, messages.get("pair.time", "time", TIME.format(Instant.ofEpochSecond(row.time()))),
                        "pair.items-line",
                        "direction", direction, "player", Text.literal(event.playerName()), "value", worth(row, symbol),
                        "source", Text.literal(event.source()), "item", item);
                continue;
            }
            messages.sendPrefixed(sender, messages.get("pair.time", "time", TIME.format(Instant.ofEpochSecond(row.time()))),
                    "pair.line",
                    "direction", direction, "player", Text.literal(event.playerName()),
                    "action", Text.literal(event.action()), "amount", Text.money(event.amount(), symbol),
                    "source", Text.literal(event.source()), "item", item);
        }
    }

    // " worth ~$2,400,000.00 (2 unpriced)"; empty for rows written before items were valued
    private String worth(Ledger.Row row, String symbol) {
        com.mystipixel.econguard.data.ItemNote worth = row.worth();
        if (worth == null) {
            return "";
        }
        String value = worth.value() > 0 || worth.unvalued() == 0
                ? messages.get("items.value", "amount", Text.money(worth.value(), symbol)) : "";
        String unpriced = worth.unvalued() > 0
                ? messages.get("items.unpriced", "count", String.valueOf(worth.unvalued())) : "";
        return value + unpriced;
    }

    private void sendTotal(CommandSender sender, String name, double[] total, String symbol) {
        if (total == null) {
            messages.send(sender, "pair.received-nothing", "player", Text.literal(name));
            return;
        }
        messages.send(sender, "pair.received", "player", Text.literal(name), "amount", Text.money(total[1], symbol),
                "count", String.valueOf((long) total[0]));
    }

    // /econguard alts <player>
    private void alts(CommandSender sender, String[] args) {
        if (args.length < 2) {
            messages.send(sender, "alts.usage");
            return;
        }
        if (!service.linked().enabled()) {
            messages.send(sender, "alts.disabled");
            return;
        }
        String player = Text.literal(args[1]);
        Target target = target(args[1]);
        List<LinkedAccounts.Linked> accounts;
        try {
            accounts = service.linked().of(target.uuid());
        } catch (java.sql.SQLException exception) {
            plugin.getLogger().warning("Could not read linked accounts: " + exception.getMessage());
            messages.send(sender, "alts.failed");
            return;
        }
        if (accounts.isEmpty()) {
            if (target.unknown()) {
                messages.send(sender, "unknown-player", "player", player);
            } else {
                messages.send(sender, "alts.empty", "player", player);
            }
            return;
        }
        messages.send(sender, "alts.header", "player", player, "count", String.valueOf(accounts.size()),
                "days", String.valueOf(service.linked().days()));
        for (LinkedAccounts.Linked account : accounts) {
            messages.send(sender, "alts.line",
                    "account", Text.literal(account.name() == null ? account.uuid().toString() : account.name()),
                    "time", TIME.format(Instant.ofEpochSecond(account.lastSeen())));
        }
    }

    private void stats(CommandSender sender) {
        List<Flag> flags = service.getFlags();
        long ledgerRows = service.ledgerCount();
        messages.send(sender, "stats.header");
        String rows = ledgerRows < 0 ? messages.get("stats.ledger-rows-unknown") : String.valueOf(ledgerRows);
        messages.send(sender, "stats.ledger-rows", "rows", rows);
        messages.send(sender, "stats.pending-flags", "count", String.valueOf(flags.size()));
        if (!flags.isEmpty()) {
            Map<String, Integer> byType = new TreeMap<>();
            for (Flag flag : flags) {
                byType.merge(flag.type(), 1, Integer::sum);
            }
            for (Map.Entry<String, Integer> entry : byType.entrySet()) {
                messages.send(sender, "stats.type-line", "type", Text.literal(entry.getKey()), "count", String.valueOf(entry.getValue()));
            }
        }
        Map<String, Long> outcomes = service.ledger().outcomes();
        if (!outcomes.isEmpty()) {
            messages.send(sender, "stats.outcomes", "abuse", String.valueOf(outcomes.getOrDefault(Ledger.ABUSE, 0L)),
                    "legit", String.valueOf(outcomes.getOrDefault(Ledger.LEGIT, 0L)),
                    "other", String.valueOf(outcomes.getOrDefault("", 0L)));
        }
    }

    private void usage(CommandSender sender) {
        messages.sendList(sender, "help");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("econguard.admin")) {
            return Collections.emptyList();
        }
        if (args.length == 1) {
            return filter(Arrays.asList("flags", "history", "pair", "who-paid", "alts", "economy", "stats", "reload"), args[0]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("flags")) {
            return filter(Arrays.asList("mark", "clear", "note", "cleared", "open", "reviewing", "abuse"), args[1]);
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("flags") && args[1].equalsIgnoreCase("mark")) {
            return filter(Arrays.asList("reviewing", "legit", "abuse", "open"), args[3]);
        }
        if (args.length > 2 && args[0].equalsIgnoreCase("history")) {
            return filter(HistoryQuery.KEYS.stream()
                    .filter(key -> !key.equals(HistoryQuery.PROFILE) || profiles.present()).toList(), args[args.length - 1]);
        }
        boolean nameSlot = (args.length == 2 && (args[0].equalsIgnoreCase("history") || args[0].equalsIgnoreCase("who-paid")
                || args[0].equalsIgnoreCase("alts")))
                || (args.length == 3 && args[0].equalsIgnoreCase("flags"))
                || ((args.length == 2 || args.length == 3) && args[0].equalsIgnoreCase("pair"));
        if (nameSlot) {
            List<String> names = new ArrayList<>();
            Bukkit.getOnlinePlayers().forEach(p -> names.add(p.getName()));
            return filter(names, args[args.length - 1]);
        }
        return Collections.emptyList();
    }

    private List<String> filter(List<String> options, String prefix) {
        String lower = prefix.toLowerCase();
        List<String> out = new ArrayList<>();
        for (String option : options) {
            if (option.toLowerCase().startsWith(lower)) {
                out.add(option);
            }
        }
        return out;
    }
}
