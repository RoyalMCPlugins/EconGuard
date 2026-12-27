# EconGuard

A shared record of the money your economy plugins move, for Paper servers. It flags suspicious patterns for staff to review. It does not move money and does not punish anyone by itself.

- One history per player of payments, sales and trades, across all plugins that report to it
- Flags and alerts in chat, in the console and on Discord
- A daily report of what the server paid out and took out
- SQLite for one server, or MySQL and MariaDB to share one history between servers
- An open API, so any plugin can report to it

## Requirements

Paper 26.2 or newer on Java 25. Nothing else is needed. EssentialsX, EcoBits, RoyalBazaar and RoyalSkyblock are optional.

## Documentation

- Setup, commands and detection settings: https://royalmcplugins.github.io/plugins/econguard/
- Reporting from your own plugin: https://royalmcplugins.github.io/plugins/econguard/developers

### Several servers, one ledger

See [Storage and several servers](https://royalmcplugins.github.io/plugins/econguard/storage#one-history-across-servers).

## Download

[GitHub releases](https://github.com/RoyalMCPlugins/EconGuard/releases)

## Building

With Maven and JDK 25. This writes `target/EconGuard.jar`:

```bash
mvn -DskipTests package
```

## License

MIT, see [LICENSE](LICENSE).
