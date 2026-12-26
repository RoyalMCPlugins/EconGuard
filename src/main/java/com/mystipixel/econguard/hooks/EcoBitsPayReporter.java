package com.mystipixel.econguard.hooks;

import com.mystipixel.econguard.api.EconGuardAPI;
import com.mystipixel.econguard.api.MoneyEvent;
import com.willfp.ecobits.events.CurrencyGainEvent;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Reports EcoBits pay commands ({@code /ecobits pay}, {@code /<currency> pay}, {@code /pay}) for the
 * currency EcoBits gives to Vault. EcoBits announces who gained money but not who paid, so the payer
 * comes from the command being run when the gain arrives. Only loaded when EcoBits is installed.
 */
public final class EcoBitsPayReporter implements Listener {

    /** A pay command a player has just sent; EcoBits runs it, and credits the receiver, in the same tick. */
    private record Typed(UUID payer, String payerName, int tick, List<String> words) { }

    private final EconGuardAPI ledger;
    private final BooleanSupplier enabled;
    private final Function<UUID, String> profile;
    private Typed typed;

    public EcoBitsPayReporter(EconGuardAPI ledger, BooleanSupplier enabled, Function<UUID, String> profile) {
        this.ledger = ledger;
        this.enabled = enabled;
        this.profile = profile;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        typed = null;
        if (!enabled.getAsBoolean()) {
            return;
        }
        List<String> words = words(event.getMessage());
        if (!isPay(words) || ownedByAnotherPlugin(label(event.getMessage()))) {
            return;
        }
        Player payer = event.getPlayer();
        typed = new Typed(payer.getUniqueId(), payer.getName(), Bukkit.getCurrentTick(), words);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onGain(CurrencyGainEvent event) {
        Typed command = typed;
        // commands run on the main thread; a gain from anywhere else is not this payment
        if (command == null || !Bukkit.isPrimaryThread()) {
            return;
        }
        if (command.tick() != Bukkit.getCurrentTick()) {
            typed = null;
            return;
        }
        OfflinePlayer receiver = event.getPlayer();
        BigDecimal amount = event.getAmountGained();
        // EconGuard's thresholds are in the server's money, which is the currency EcoBits gives to Vault
        if (!event.getCurrency().isRegisteredWithVault()
                || !names(command.words(), receiver.getName(), amount)) {
            return;
        }
        typed = null;
        for (MoneyEvent row : PayRows.transfer(command.payer(), command.payerName(), receiver.getUniqueId(),
                receiver.getName(), amount.doubleValue(), profile)) {
            ledger.record(row);
        }
    }

    /** "/SBCoins Pay Alex 5" as [sbcoins, pay, alex, 5]; a namespace on the command ("ecobits:pay") is dropped. */
    static List<String> words(String message) {
        String line = message == null ? "" : message.trim();
        if (line.startsWith("/")) {
            line = line.substring(1);
        }
        if (line.isEmpty()) {
            return List.of();
        }
        String[] parts = line.toLowerCase(java.util.Locale.ROOT).split("\\s+");
        parts[0] = parts[0].substring(parts[0].indexOf(':') + 1);
        return Arrays.asList(parts);
    }

    /** The command as typed, namespace kept ("ecobits:pay"), so the lookup finds that plugin's command. */
    static String label(String message) {
        String line = message == null ? "" : message.trim();
        if (line.startsWith("/")) {
            line = line.substring(1);
        }
        int end = line.indexOf(' ');
        return (end < 0 ? line : line.substring(0, end)).toLowerCase(java.util.Locale.ROOT);
    }

    /** The pay shortcut itself, or the pay subcommand of a currency command. */
    static boolean isPay(List<String> words) {
        return words.size() >= 3 && (words.get(0).equals("pay") || words.get(1).equals("pay"));
    }

    /** Whether the command names this receiver and this exact amount after its first word. */
    static boolean names(List<String> words, String receiverName, BigDecimal amount) {
        if (receiverName == null || amount == null) {
            return false;
        }
        boolean receiver = false;
        boolean sum = false;
        for (String word : words.subList(1, words.size())) {
            if (word.equalsIgnoreCase(receiverName)) {
                receiver = true;
                continue;
            }
            try {
                sum |= new BigDecimal(word).compareTo(amount) == 0;
            } catch (NumberFormatException notANumber) {
                // a currency id or the word "pay"
            }
        }
        return receiver && sum;
    }

    // Another plugin's /pay would move its own money; an unknown or unowned command is left to the gain check.
    private static boolean ownedByAnotherPlugin(String label) {
        Command command = Bukkit.getCommandMap().getCommand(label);
        return command instanceof PluginIdentifiableCommand owned
                && !"EcoBits".equalsIgnoreCase(owned.getPlugin().getName());
    }
}
