package org.orchard.woodshed.pull;

import org.orchard.woodshed.store.Digest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Decides whether a stored blob may be served, hashing it only when its size or modification time has changed. */
final class StoredBlobs {

    private static final Logger log = LoggerFactory.getLogger(StoredBlobs.class);

    /** Stored files found to match their digest, as they were then. */
    private final Map<Digest, Stamp> verified = new ConcurrentHashMap<>();

    void forget(Digest digest) {
        verified.remove(digest);
    }

/**
 * Whether the stored file may be served. It is hashed once, and again only when its size or modification
 * time has changed; a response holding the whole blob is also verified as it is sent.
 */
boolean intact(Digest digest, Path file) {
    try {
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
        Stamp stamp = new Stamp(attributes.size(), attributes.lastModifiedTime());
        if (stamp.equals(verified.get(digest))) {
            return true;
        }
        MessageDigest sha = Digest.sha256();
        try (InputStream in = new DigestInputStream(Files.newInputStream(file), sha)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        if (!digest.matches(sha)) {
            return false;
        }
        verified.put(digest, stamp);
        return true;
    } catch (IOException e) {
        log.warn("Cannot read stored {}: {}", digest, e.toString());
        return false;
    }
}

    private record Stamp(long size, FileTime modified) {
    }
}
