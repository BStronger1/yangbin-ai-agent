package com.yangbin.yangbinaiagent.storage;

import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** Owns the only live writer for each account within each registered schema. */
@Service
public class AccountStorageRegistry {
    public record StorageHealthSnapshot(int segmentCount, long loadedFrames, long corruptFramesSkipped,
                                        long compactionCount, long totalBytes, int retainedRecords) {}
    private final Path root;
    private final long maxSegmentBytes;
    private final boolean fsync;
    private final Map<String,Namespace<?>> namespaces = new ConcurrentHashMap<>();

    @Autowired
    public AccountStorageRegistry(@Value("${app.governance.dir:tmp/governance}") String root,
                                  @Value("${app.storage.wal.max-segment-bytes:1048576}") long maxSegmentBytes,
                                  @Value("${app.storage.wal.fsync:true}") boolean fsync) {
        this(Path.of(root), maxSegmentBytes, fsync);
    }

    public AccountStorageRegistry(Path root, long maxSegmentBytes, boolean fsync) {
        if (maxSegmentBytes <= 0) throw new IllegalArgumentException("Invalid segment size");
        this.root = root.toAbsolutePath().normalize();
        this.maxSegmentBytes = maxSegmentBytes;
        this.fsync = fsync;
    }

    public boolean fsyncEnabled() { return fsync; }
    public long maxSegmentBytes() { return maxSegmentBytes; }

    public final class Namespace<T> {
        private final String name;
        private final WalSegmentedStore.Codec<T> codec;
        private final int maxRetained;
        private final Map<String,WalSegmentedStore<T>> stores = new ConcurrentHashMap<>();

        private Namespace(String name, WalSegmentedStore.Codec<T> codec, int maxRetained) {
            this.name = name;
            this.codec = Objects.requireNonNull(codec);
            this.maxRetained = maxRetained;
        }

        public WalSegmentedStore<T> open(String ownerId) {
            requireOwner(ownerId);
            return stores.computeIfAbsent(ownerId, id -> new WalSegmentedStore<>(
                    root, id, name, codec, maxSegmentBytes, fsync, maxRetained));
        }
    }

    public <T> Namespace<T> register(String name, WalSegmentedStore.Codec<T> codec, int maxRetained) {
        WalSegmentedStore.validateNamespace(name);
        if (maxRetained <= 0) throw new IllegalArgumentException("Invalid retention");
        var namespace = new Namespace<>(name, codec, maxRetained);
        if (namespaces.putIfAbsent(name, namespace) != null) throw new IllegalStateException("Duplicate storage namespace");
        return namespace;
    }

    private WalSegmentedStore<?> registered(String ownerId, String name) {
        requireOwner(ownerId);
        WalSegmentedStore.validateNamespace(name);
        Namespace<?> namespace = namespaces.get(name);
        if (namespace == null) throw new IllegalArgumentException("Unknown storage namespace");
        return namespace.open(ownerId);
    }

    public void compact(String ownerId, String namespace) { registered(ownerId, namespace).compact(); }

    public String exportConsistentSnapshot(String ownerId, String namespace, Path target) {
        return registered(ownerId, namespace).exportConsistentSnapshot(target);
    }

    public StorageHealthSnapshot health(String ownerId) {
        requireOwner(ownerId);
        int segments = 0, retained = 0;
        long loaded = 0, corrupt = 0, compactions = 0, bytes = 0;
        for (var namespace : namespaces.values()) {
            var health = namespace.open(ownerId).health();
            segments += health.segmentCount(); retained += health.retainedRecords();
            loaded += health.loadedFrames(); corrupt += health.corruptFramesSkipped();
            compactions += health.compactionCount(); bytes += health.totalBytes();
        }
        return new StorageHealthSnapshot(segments, loaded, corrupt, compactions, bytes, retained);
    }

    private static void requireOwner(String owner) {
        if (!UserContext.validId(owner)) throw new IllegalArgumentException("Invalid storage owner");
    }
}
