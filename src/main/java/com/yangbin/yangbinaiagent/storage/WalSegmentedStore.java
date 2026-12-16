package com.yangbin.yangbinaiagent.storage;

import com.yangbin.yangbinaiagent.security.UserContext;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** One writer instance per (root, owner, namespace). The codec supplies immutable, owner-checked values. */
public final class WalSegmentedStore<T> {
    public static final long DEFAULT_SEGMENT_BYTES = 1L << 20;
    private static final int HEADER = 24, MAX_PAYLOAD = 16 << 20;
    private static final byte[] MAGIC = "YBWL1 ".getBytes(US_ASCII);
    private static final Pattern FRAME = Pattern.compile("YBWL1 [0-9a-fA-F]{8} [0-9a-fA-F]{8} ");
    private static final Pattern SEGMENT = Pattern.compile("seg-([0-9]{6,18})\\.wal");
    private static final Pattern SNAPSHOT = Pattern.compile(
            "\\{\"version\":1,\"throughSegment\":([0-9]+),\"compactions\":([0-9]+),\"records\":\\[");

    /** Encode one deterministic, single-line JSON value; reject foreign identities and malformed input. */
    public interface Codec<T> {
        String encode(String owner, T value) throws IOException;
        T decode(String owner, String json) throws IOException;
        String key(T value);
        long timestampMs(T value);
        default String category(T value) { return ""; }
        default Set<String> tags(T value) { return Set.of(); }
    }

    public record Health(int segmentCount, long loadedFrames, long corruptFramesSkipped,
                         long compactionCount, long totalBytes, int retainedRecords) {}
    private record Row<T>(T value, String key, long time, long sequence, String category, Set<String> tags) {}
    private final Comparator<Row<T>> newest = Comparator.<Row<T>>comparingLong(Row::time)
            .thenComparingLong(Row::sequence).reversed();
    private final NavigableSet<Row<T>> byTime = new TreeSet<>(newest);
    private final Map<String,Row<T>> byKey = new HashMap<>();
    private final Map<String,NavigableSet<Row<T>>> byCategory = new HashMap<>(), byTag = new HashMap<>();
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    private final Path root, directory, snapshot;
    private final String owner;
    private final Codec<T> codec;
    private final long maxSegmentBytes;
    private final int maxRetained;
    private final boolean fsync;
    private long sequence, lastSegment, throughSegment, compactions, loadedFrames, corruptFramesSkipped, walFrames;
    private boolean initialized, failed;

    public WalSegmentedStore(Path root, String owner, String namespace, Codec<T> codec,
                             long maxSegmentBytes, boolean fsync, int maxRetained) {
        if (!UserContext.validId(owner)) throw new IllegalArgumentException("Invalid storage owner");
        validateNamespace(namespace);
        if (maxSegmentBytes <= 0 || maxRetained <= 0) throw new IllegalArgumentException("Invalid storage limits");
        this.root = root.toAbsolutePath().normalize();
        this.directory = this.root.resolve(owner).resolve("wal").resolve(namespace);
        this.snapshot = directory.resolve("snapshot.json");
        this.owner = owner;
        this.codec = Objects.requireNonNull(codec);
        this.maxSegmentBytes = maxSegmentBytes;
        this.fsync = fsync;
        this.maxRetained = maxRetained;
        try {
            checkPath(directory);
            if (Files.notExists(directory, NOFOLLOW_LINKS)) return; // Queries never create empty accounts.
            if (Files.exists(snapshot, NOFOLLOW_LINKS)) loadSnapshot();
            for (var file : segments().entrySet()) {
                if (file.getKey() <= throughSegment) continue; // Crash between snapshot rename and cleanup.
                lastSegment = file.getKey();
                initialized = true;
                replay(file.getValue());
            }
        } catch (IOException | RuntimeException ex) { throw unavailable(); }
    }

    static void validateNamespace(String name) {
        if (name == null || !name.matches("[a-z][a-z0-9-]{0,47}") || name.matches("con|prn|aux|nul|com[0-9]|lpt[0-9]"))
            throw new IllegalArgumentException("Invalid storage namespace");
    }

    static void checkPath(Path path) throws IOException {
        Path part = path.getRoot();
        for (Path component : path) {
            part = part.resolve(component);
            if (Files.notExists(part, NOFOLLOW_LINKS)) break;
            var attributes = Files.readAttributes(part, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || attributes.isOther()) throw new IOException("Unsafe storage path");
        }
    }

    private static IllegalStateException unavailable() { return new IllegalStateException("WAL storage unavailable"); }

    private Path segment(long number) {
        return directory.resolve(String.format(Locale.ROOT, "seg-%06d.wal", number));
    }

    private SortedMap<Long,Path> segments() throws IOException {
        var result = new TreeMap<Long,Path>();
        try (var files = Files.newDirectoryStream(directory, "seg-*.wal")) {
            for (Path file : files) {
                var matcher = SEGMENT.matcher(file.getFileName().toString());
                if (!matcher.matches()) throw new IOException("Invalid WAL segment");
                long number = Long.parseLong(matcher.group(1));
                if (number < 1 || !segment(number).equals(file) || !Files.isRegularFile(file, NOFOLLOW_LINKS))
                    throw new IOException("Unsafe WAL segment");
                result.put(number, file);
            }
        }
        return result;
    }

    private Row<T> row(T value) {
        String key = codec.key(value);
        if (key == null || key.isBlank()) throw new IllegalArgumentException("Missing storage key");
        return new Row<>(value, key, codec.timestampMs(value), ++sequence,
                Objects.requireNonNull(codec.category(value)), Set.copyOf(codec.tags(value)));
    }

    private void index(Row<T> row) {
        Row<T> old = byKey.get(row.key());
        if (old != null) remove(old);
        byKey.put(row.key(), row);
        byTime.add(row);
        byCategory.computeIfAbsent(row.category(), k -> new TreeSet<>(newest)).add(row);
        for (String tag : row.tags()) byTag.computeIfAbsent(tag, k -> new TreeSet<>(newest)).add(row);
        if (byTime.size() > maxRetained) remove(byTime.last());
    }

    private void remove(Row<T> row) {
        byKey.remove(row.key());
        byTime.remove(row);
        removeFrom(byCategory, row.category(), row);
        for (String tag : row.tags()) removeFrom(byTag, tag, row);
    }

    private void removeFrom(Map<String,NavigableSet<Row<T>>> index, String label, Row<T> row) {
        var rows = index.get(label);
        rows.remove(row);
        if (rows.isEmpty()) index.remove(label);
    }

    public boolean initialized() {
        lock.readLock().lock();
        try { return initialized; } finally { lock.readLock().unlock(); }
    }

    public Optional<T> get(String key) {
        lock.readLock().lock();
        try { return Optional.ofNullable(byKey.get(key)).map(Row::value); }
        finally { lock.readLock().unlock(); }
    }

    /** Newest first; all tags must match. Start from the smallest ordered candidate index. */
    public List<T> query(String category, Set<String> tags, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid WAL page");
        Set<String> required = Set.copyOf(tags);
        lock.readLock().lock();
        try {
            var candidates = category == null ? byTime : byCategory.get(category);
            if (candidates == null) return List.of();
            for (String tag : required) {
                var rows = byTag.get(tag);
                if (rows == null) return List.of();
                if (rows.size() < candidates.size()) candidates = rows;
            }
            return candidates.stream().filter(r -> category == null || category.equals(r.category()))
                    .filter(r -> r.tags().containsAll(required)).skip(offset).limit(limit).map(Row::value).toList();
        } finally { lock.readLock().unlock(); }
    }

    /** A single immutable view for full-retention analytics and compound predicates. */
    public List<T> records() {
        lock.readLock().lock();
        try { return byTime.descendingSet().stream().map(Row::value).toList(); }
        finally { lock.readLock().unlock(); }
    }

    private byte[] payload(T value) throws IOException {
        String json = codec.encode(owner, value);
        byte[] bytes = json.getBytes(UTF_8);
        if (bytes.length == 0 || bytes.length > MAX_PAYLOAD || json.indexOf('\n') >= 0 || json.indexOf('\r') >= 0)
            throw new IllegalArgumentException("Invalid WAL payload");
        return bytes;
    }

    /** Import an old journal exactly once, as one atomic checkpoint rather than a partial series of appends. */
    public void initialize(List<T> values) {
        lock.writeLock().lock();
        try {
            if (failed) throw unavailable();
            if (initialized || values.isEmpty()) return;
            for (T value : values) index(row(value));
            checkpoint();
        } catch (IOException | RuntimeException ex) {
            if (!initialized) {
                byKey.clear(); byTime.clear(); byTag.clear(); byCategory.clear();
            }
            throw unavailable();
        } finally { lock.writeLock().unlock(); }
    }

    public void append(T value) {
        lock.writeLock().lock();
        try {
            if (failed) throw unavailable();
            Row<T> next = row(value);
            byte[] data = payload(value);
            CRC32 crc = new CRC32();
            crc.update(data);
            byte[] header = String.format(Locale.ROOT, "YBWL1 %08x %08x ", data.length, crc.getValue()).getBytes(US_ASCII);
            var frame = ByteBuffer.allocate(HEADER + data.length + 1).put(header).put(data).put((byte)'\n').flip();
            ensureDirectory();
            if (walFrames >= Math.max(256, 2L * maxRetained)) checkpoint();
            boolean roll = lastSegment == throughSegment;
            if (!roll) {
                Path current = segment(lastSegment);
                var attrs = Files.readAttributes(current, BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (!attrs.isRegularFile()) throw unavailable();
                roll = attrs.size() > 0 && attrs.size() + frame.remaining() > maxSegmentBytes;
            }
            Path path = segment(roll ? lastSegment + 1 : lastSegment);
            // CREATE_NEW atomically claims a fresh segment. A partial first frame is recovered like any torn tail.
            try (var channel = FileChannel.open(path, WRITE, roll ? CREATE_NEW : APPEND, NOFOLLOW_LINKS)) {
                while (frame.hasRemaining()) channel.write(frame);
                if (fsync) channel.force(true);
            }
            if (roll) {
                lastSegment++;
                if (fsync) syncDirectory(directory);
            }
            initialized = true;
            loadedFrames++; walFrames++;
            index(next);
        } catch (IOException ex) {
            failed = true; // Never append behind a potentially incomplete write in this instance.
            throw unavailable();
        } finally { lock.writeLock().unlock(); }
    }

    private void ensureDirectory() throws IOException {
        checkPath(directory);
        if (Files.notExists(directory, NOFOLLOW_LINKS)) {
            Files.createDirectories(directory);
            checkPath(directory);
        }
    }

    private static ByteBuffer read(FileChannel channel, int size) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(size);
        while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw new EOFException();
        return buffer.flip();
    }

    private void replay(Path path) throws IOException {
        long goodEnd = 0, size;
        try (var channel = FileChannel.open(path, READ, NOFOLLOW_LINKS)) {
            size = channel.size();
            while (channel.position() < size) {
                long start = channel.position();
                if (size - start < HEADER) { corruptFramesSkipped++; break; }
                String header = US_ASCII.decode(read(channel, HEADER)).toString();
                boolean aligned = FRAME.matcher(header).matches();
                long length = aligned ? Long.parseLong(header, 6, 14, 16) : 0;
                if (length < 1 || length > MAX_PAYLOAD || length >= size - channel.position()) {
                    corruptFramesSkipped++;
                    resync(channel, start + 1);
                    continue;
                }
                ByteBuffer bytes = read(channel, (int)length + 1);
                if (bytes.get((int)length) != '\n') {
                    corruptFramesSkipped++;
                    resync(channel, start + 1);
                    continue;
                }
                bytes.limit((int)length);
                CRC32 crc = new CRC32();
                crc.update(bytes.array(), 0, (int)length);
                if (crc.getValue() != Long.parseLong(header, 15, 23, 16)) {
                    corruptFramesSkipped++;
                    // A changed length can end exactly at a later frame's LF. Do not swallow that frame.
                    for (int i = 0; i < length; i++) if (bytes.get(i) == '\n') {
                        resync(channel, start + 1);
                        break;
                    }
                    continue;
                }
                try {
                    String json = UTF_8.newDecoder().decode(bytes).toString();
                    index(row(codec.decode(owner, json)));
                } catch (IOException | IllegalArgumentException invalid) {
                    corruptFramesSkipped++;
                    continue;
                }
                loadedFrames++; walFrames++;
                goodEnd = channel.position();
            }
        }
        // Never truncate a good suffix just because one middle frame was corrupt.
        if (goodEnd < size) try (var channel = FileChannel.open(path, WRITE, NOFOLLOW_LINKS)) {
            channel.truncate(goodEnd);
            channel.force(true);
        }
    }

    /** Only a damaged length/delimiter needs a scan. Every candidate still goes through CRC and codec checks. */
    private static void resync(FileChannel channel, long offset) throws IOException {
        channel.position(offset);
        ByteBuffer buffer = ByteBuffer.allocate(8192);
        int matched = 0;
        while (channel.read(buffer) > 0) {
            buffer.flip();
            while (buffer.hasRemaining()) {
                byte b = buffer.get();
                matched = b == MAGIC[matched] ? matched + 1 : b == MAGIC[0] ? 1 : 0;
                if (matched == MAGIC.length) {
                    channel.position(channel.position() - buffer.remaining() - MAGIC.length);
                    return;
                }
            }
            buffer.clear();
        }
    }

    public void compact() {
        lock.writeLock().lock();
        try {
            if (failed) throw unavailable();
            if (initialized) checkpoint(); // Do not mask a legacy-only journal with an empty snapshot.
        } catch (IOException ex) { throw unavailable(); }
        finally { lock.writeLock().unlock(); }
    }

    private void checkpoint() throws IOException {
        ensureDirectory();
        Path tmp = directory.resolve("snapshot.json.tmp");
        checkPath(tmp);
        checkPath(snapshot);
        Files.deleteIfExists(tmp); // Stale, never authoritative after a crash.
        writeSnapshot(tmp, true);
        Files.move(tmp, snapshot, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        // Set the high-water mark before cleanup, even if a later deletion fails.
        initialized = true;
        throughSegment = lastSegment;
        compactions++;
        walFrames = 0;
        syncDirectory(directory);
        for (var entry : segments().entrySet()) if (entry.getKey() <= throughSegment) Files.delete(entry.getValue());
    }

    /** Return the SHA-256 of exactly the exported bytes, not of internal checkpoint metadata. */
    public String exportConsistentSnapshot(Path targetFile) {
        Path target = targetFile.toAbsolutePath().normalize();
        if (target.getParent() == null || target.equals(root) || target.startsWith(root)
                && (!target.getParent().equals(root) || UserContext.validId(target.getFileName().toString())))
            throw new IllegalArgumentException("Cannot export into managed account storage");
        lock.readLock().lock();
        try {
            checkPath(target);
            Files.createDirectories(target.getParent());
            checkPath(target);
            Path tmp = Files.createTempFile(target.getParent(), ".yb-export-", ".tmp");
            try {
                String digest = writeSnapshot(tmp, false);
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                syncDirectory(target.getParent());
                return digest;
            } finally { Files.deleteIfExists(tmp); }
        } catch (IOException ex) { throw unavailable(); }
        finally { lock.readLock().unlock(); }
    }

    private static void syncDirectory(Path dir) throws IOException {
        // Windows does not support opening directories as FileChannels. File contents are still forced.
        if (File.separatorChar != '\\') try (var channel = FileChannel.open(dir, READ)) { channel.force(true); }
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static String footer(MessageDigest digest) {
        return "],\"sha256\":\"" + HexFormat.of().formatHex(digest.digest()) + "\"}";
    }

    private String writeSnapshot(Path file, boolean internal) throws IOException {
        MessageDigest digest = sha256();
        try (var channel = FileChannel.open(file, WRITE, internal ? CREATE_NEW : TRUNCATE_EXISTING, NOFOLLOW_LINKS);
             var out = new BufferedOutputStream(java.nio.channels.Channels.newOutputStream(channel))) {
            var body = new java.security.DigestOutputStream(out, digest);
            String header = internal ? "{\"version\":1,\"throughSegment\":" + lastSegment + ",\"compactions\":"
                    + (compactions + 1) + ",\"records\":[" : "[";
            body.write((header + "\n").getBytes(US_ASCII));
            boolean first = true;
            for (Row<T> row : byTime.descendingSet()) {
                if (!first) body.write(',');
                body.write(payload(row.value()));
                body.write('\n');
                first = false;
            }
            if (internal) out.write((footer(digest) + "\n").getBytes(US_ASCII));
            else body.write("]\n".getBytes(US_ASCII));
            out.flush();
            channel.force(true);
            return internal ? null : HexFormat.of().formatHex(digest.digest());
        }
    }

    private void loadSnapshot() throws IOException {
        if (!Files.isRegularFile(snapshot, NOFOLLOW_LINKS)) throw unavailable();
        MessageDigest digest = sha256();
        try (var reader = new BufferedReader(new InputStreamReader(Files.newInputStream(snapshot, NOFOLLOW_LINKS),
                UTF_8.newDecoder()))) {
            String header = reader.readLine();
            var match = SNAPSHOT.matcher(Objects.requireNonNull(header));
            if (!match.matches()) throw unavailable();
            digest.update((header + "\n").getBytes(UTF_8));
            throughSegment = lastSegment = Long.parseLong(match.group(1));
            compactions = Long.parseLong(match.group(2));
            boolean first = true;
            String line;
            while ((line = reader.readLine()) != null && !line.startsWith("]")) {
                if (line.length() > MAX_PAYLOAD + 1 || !first && !line.startsWith(",")) throw unavailable();
                digest.update((line + "\n").getBytes(UTF_8));
                index(row(codec.decode(owner, first ? line : line.substring(1))));
                first = false;
            }
            if (!footer(digest).equals(line) || reader.readLine() != null) throw unavailable();
            initialized = true;
        }
    }

    public Health health() {
        lock.readLock().lock();
        try {
            checkPath(directory);
            long bytes = 0;
            int count = 0;
            if (Files.exists(directory, NOFOLLOW_LINKS)) {
                for (Path file : segments().values()) { bytes += Files.size(file); count++; }
                if (Files.exists(snapshot, NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(snapshot, NOFOLLOW_LINKS)) throw unavailable();
                    bytes += Files.size(snapshot);
                }
            }
            return new Health(count, loadedFrames, corruptFramesSkipped, compactions, bytes, byKey.size());
        } catch (IOException ex) { throw unavailable(); }
        finally { lock.readLock().unlock(); }
    }
}
