package com.mystipixel.econguard.util;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Turns an address into a keyed hash (HMAC-SHA-256), so the address itself is never stored. The key stays in
 * a file outside the database; servers sharing a database need the same file.
 */
public final class AddressKey {

    private static final int BYTES = 32;

    private final byte[] key;

    AddressKey(byte[] key) {
        this.key = key.clone();
    }

    /** Reads the key file, creating it with a random key the first time. */
    public static AddressKey fromFile(Path file) throws IOException {
        if (!Files.exists(file)) {
            byte[] fresh = new byte[BYTES];
            new SecureRandom().nextBytes(fresh);
            // moved into place once whole, so a crash never leaves an empty key file
            Path fresher = file.resolveSibling(file.getFileName() + ".tmp");
            Files.deleteIfExists(fresher);
            createPrivate(fresher);
            Files.writeString(fresher, Base64.getEncoder().encodeToString(fresh) + "\n", StandardCharsets.UTF_8);
            Files.move(fresher, file);
        }
        byte[] key;
        try {
            key = Base64.getDecoder().decode(Files.readString(file, StandardCharsets.UTF_8).trim());
        } catch (IllegalArgumentException notBase64) {
            throw new IOException(file.getFileName() + " does not hold a key");
        }
        if (key.length < 16) {
            throw new IOException(file.getFileName() + " does not hold a whole key");
        }
        return new AddressKey(key);
    }

    // owner-only from the moment it exists
    private static void createPrivate(Path file) throws IOException {
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException windows) {
            Files.createFile(file);
        }
    }

    /** Tells two keys apart without giving either away. */
    public String fingerprint() {
        return hmac("econguard address key".getBytes(StandardCharsets.UTF_8));
    }

    /** The hash of an address, or null for one that cannot tell players apart. IPv6 counts by its /64. */
    public String hash(InetAddress address) {
        if (address == null) {
            return null;
        }
        byte[] raw = address.getAddress();
        if (address instanceof Inet6Address && mapped(raw)) {
            try {
                return hash(InetAddress.getByAddress(Arrays.copyOfRange(raw, 12, 16)));
            } catch (java.net.UnknownHostException impossible) {
                return null;
            }
        }
        if (shared(address, raw)) {
            return null;
        }
        return hmac(address instanceof Inet6Address ? Arrays.copyOf(raw, 8) : raw);
    }

    // ::ffff:a.b.c.d is really IPv4
    private static boolean mapped(byte[] raw) {
        for (int i = 0; i < 10; i++) {
            if (raw[i] != 0) {
                return false;
            }
        }
        return raw[10] == (byte) 0xff && raw[11] == (byte) 0xff;
    }

    // Loopback, private ranges, link-local and carrier-grade NAT: a player on one is almost always behind a
    // proxy that does not forward addresses, where everybody has the same.
    private static boolean shared(InetAddress address, byte[] raw) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()) {
            return true;
        }
        if (address instanceof Inet4Address) {
            return (raw[0] & 0xff) == 100 && (raw[1] & 0xc0) == 64;
        }
        return (raw[0] & 0xfe) == 0xfc;
    }

    private String hmac(byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data)).substring(0, 40);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HmacSHA256 unavailable", exception);
        }
    }
}
