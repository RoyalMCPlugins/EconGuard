package com.mystipixel.econguard.service;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;

import java.util.logging.Logger;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AlerterTest {

    @Test
    void flagsAndAlertsGoToTheirOwnWebhook() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("notify-staff", false);
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("alerter-test"));
        DiscordWebhook alerts = mock(DiscordWebhook.class);
        DiscordWebhook flags = mock(DiscordWebhook.class);
        Alerter alerter = new Alerter(plugin, alerts, flags);

        alerter.alert("&c[EconGuard] large payment");
        verify(alerts).send("[EconGuard] large payment");
        verify(flags, never()).send(anyString());

        alerter.flagged("&4FLAGGED Alt");
        verify(flags).send("[EconGuard] FLAGGED Alt");
        verify(alerts, never()).send("[EconGuard] FLAGGED Alt");
    }
}
