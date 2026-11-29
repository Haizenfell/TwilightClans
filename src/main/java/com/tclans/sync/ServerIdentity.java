package com.tclans.sync;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Invoke during asynchronous startup. This file is part of the server's persistent identity. */
public final class ServerIdentity {
    private ServerIdentity() {}

    public static String loadOrCreate(Path file, String configured) throws IOException {
        String requested = configured == null ? "" : configured.strip();
        if (requested.length() > 128 || requested.indexOf('\n') >= 0 || requested.indexOf('\r') >= 0)
            throw new IllegalArgumentException("server-id must contain at most 128 printable characters");
        if (Files.exists(file)) {
            String stored = Files.readString(file, StandardCharsets.UTF_8).strip();
            if (stored.isBlank() || stored.length() > 128) throw new IOException("Invalid persistent server identity");
            if (!requested.isEmpty() && !requested.equals(stored)) throw new IOException("Configured server-id differs from persistent identity");
            return stored;
        }
        String selected = requested.isEmpty() ? UUID.randomUUID().toString() : requested;
        atomicWrite(file, selected + "\n");
        return selected;
    }

    static void atomicWrite(Path file, String text) throws IOException {
        Path absolute = file.toAbsolutePath();
        Files.createDirectories(absolute.getParent());
        Path temporary = Files.createTempFile(absolute.getParent(), ".twilight-", ".tmp");
        try {
            Files.writeString(temporary, text, StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temporary, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel directory = FileChannel.open(absolute.getParent(), StandardOpenOption.READ)) { directory.force(true); }
        } finally { Files.deleteIfExists(temporary); }
    }
}
