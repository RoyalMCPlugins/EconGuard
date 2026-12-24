package com.mystipixel.econguard.command;

import com.mystipixel.econguard.EconGuardPlugin;
import com.mystipixel.econguard.api.Flag;
import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.data.Ledger;
import com.mystipixel.econguard.message.MessageManager;
import com.mystipixel.econguard.service.EconGuardService;
import com.mystipixel.econguard.util.Text;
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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

public final class EconGuardCommand implements CommandExecutor, TabCompleter {
    private static final int MAX_LIMIT = 50;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM/dd HH:mm").withZone(ZoneId.systemDefault());

    private final EconGuardPlugin plugin;
    private final EconGuardService service;
    private final MessageManager messages;

    public EconGuardCommand(EconGuardPlugin plugin, EconGuardService service, MessageManager messages) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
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
        if (args.length >= 2 && args[1].equalsIgnoreCase("clear")) {
            if (args.length >= 3) {
                Target target = target(args[2]);
                boolean cleared = service.clearFlag(target.uuid(), sender.getName());
                if (cleared) {
                    messages.send(sender, "flags.cleared-one", "player", Text.literal(args[2]));
                } else if (target.unknown()) {
                    messages.send(sender, "unknown-player", "player", Text.literal(args[2]));
                } else {
                    messages.send(sender, "flags.not-found", "player", Text.literal(args[2]));
                }
            } else {
                service.clearFlags(sender.getName());
                messages.send(sender, "flags.cleared-all");
            }
            return;
        }
        List<Flag> flags = service.getFlags();
        if (flags.isEmpty()) {
            messages.send(sender, "flags.empty");
            return;
        }
        messages.send(sender, "flags.header", "count", String.valueOf(flags.size()));
        long now = Instant.now().getEpochSecond();
        for (Flag flag : flags) {
            long minutesAgo = Math.max(0L, (now - flag.timestamp()) / 60L);
            messages.send(sender, "flags.line", "player", Text.literal(flag.playerName()), "type", Text.literal(flag.type()),
                    "reason", Text.literal(flag.reason()), "minutes", String.valueOf(minutesAgo));
        }
    }

    private void history(CommandSender sender, String[] args) {
        if (args.length < 2) {
            messages.send(sender, "history.usage");
            return;
        }
        Integer limit = limit(sender, args, 2);
        if (limit == null) {
            return;
        }
        Target target = target(args[1]);
        List<Ledger.Row> history = service.historyRows(target.uuid(), limit);
        if (history.isEmpty()) {
            if (target.unknown()) {
                messages.send(sender, "unknown-player", "player", Text.literal(args[1]));
                return;
            }
            messages.send(sender, "history.empty", "player", Text.literal(args[1]));
            return;
        }
        String symbol = plugin.getConfig().getString("currency-symbol", "$");
        messages.send(sender, "history.header", "player", Text.literal(args[1]), "count", String.valueOf(history.size()));
        for (Ledger.Row row : history) {
            MoneyEvent event = row.event();
            String direction = event.incoming() ? messages.get("history.incoming") : messages.get("history.outgoing");
            String party = event.hasCounterparty()
                    ? messages.get("history.counterparty", "name", Text.literal(event.counterpartyName())) : "";
            String item = event.item() == null ? "" : messages.get("history.item", "item", Text.literal(event.item()));
            if (row.items()) {
                // items changed hands: there is no money amount to show
                messages.sendPrefixed(sender, messages.get("history.time", "time", TIME.format(Instant.ofEpochSecond(row.time()))),
                        "history.items-line",
                        "direction", direction, "value", worth(row, symbol), "source", Text.literal(event.source()),
                        "counterparty", party, "item", item);
                continue;
            }
            messages.sendPrefixed(sender, messages.get("history.time", "time", TIME.format(Instant.ofEpochSecond(row.time()))),
                    "history.line",
                    "direction", direction, "amount", Text.money(event.amount(), symbol),
                    "source", Text.literal(event.source()), "action", Text.literal(event.action()), "counterparty", party, "item", item);
        }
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
            return filter(Arrays.asList("flags", "history", "pair", "stats", "reload"), args[0]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("flags")) {
            return filter(Collections.singletonList("clear"), args[1]);
        }
        boolean nameSlot = (args.length == 2 && args[0].equalsIgnoreCase("history"))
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
