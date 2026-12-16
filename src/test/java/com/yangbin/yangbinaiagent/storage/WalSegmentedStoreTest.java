package com.yangbin.yangbinaiagent.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

class WalSegmentedStoreTest {
    private static final String A = "a".repeat(32), B = "b".repeat(32);
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path root;
    private record Item(String id, long time, String category, List<String> tags, String text) {}
    private static final WalSegmentedStore.Codec<Item> CODEC = new WalSegmentedStore.Codec<>() {
        public String encode(String owner, Item value) throws IOException { return JSON.writeValueAsString(value); }
        public Item decode(String owner, String json) throws IOException { return JSON.readValue(json, Item.class); }
        public String key(Item value) { return value.id(); }
        public long timestampMs(Item value) { return value.time(); }
        public String category(Item value) { return value.category(); }
        public Set<String> tags(Item value) { return Set.copyOf(value.tags()); }
    };
    private Item item(int n) { return new Item("id" + n, n, "chat", List.of("ok", "test"), "记录-" + n); }
    private Path directory() { return root.resolve(A).resolve("wal/traces"); }
    private Path first() { return directory().resolve("seg-000001.wal"); }
    private WalSegmentedStore<Item> open(long bytes) {
        return new WalSegmentedStore<>(root, A, "traces", CODEC, bytes, true, 2000);
    }

    @Test void utf8ReplayAndReplacementUpdateEveryIndexAndBoundThePage() throws Exception {
        var store = open(4096);
        assertThat(store.initialized()).isFalse();
        assertThat(directory()).doesNotExist();
        store.append(item(1)); store.append(item(3)); store.append(item(2));
        var updated = new Item("id1", 5, "work", List.of("ok", "revised"), "新版本");
        store.append(updated);
        assertThat(Files.readString(first())).startsWith("YBWL1 ").contains("记录-1", "新版本");
        var replay = open(4096);
        assertThat(replay.get("id1")).contains(updated);
        assertThat(replay.query(null, Set.of(), 0, 3)).containsExactly(updated, item(3), item(2));
        assertThat(replay.query("chat", Set.of("test", "ok"), 1, 1)).containsExactly(item(2));
        assertThat(replay.query("chat", Set.of("revised"), 0, 10)).isEmpty();
        assertThat(replay.query("work", Set.of("revised"), 0, 10)).containsExactly(updated);
        assertThat(replay.health().loadedFrames()).isEqualTo(4);
        assertThat(replay.health().retainedRecords()).isEqualTo(3);
        assertThatThrownBy(() -> replay.query(null, Set.of(), -1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replay.query(null, Set.of(), 0, 1001)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rollsOnlyBetweenFramesAndReplaysInSegmentOrder() throws Exception {
        var store = open(145);
        for (int i = 0; i < 14; i++) store.append(item(i));
        assertThat(store.health().segmentCount()).isEqualTo(14);
        assertThat(directory().resolve("seg-000014.wal")).isRegularFile();
        assertThat(store.health().totalBytes()).isGreaterThan(Files.size(first()));
        var recovered = open(145);
        assertThat(recovered.records()).isEqualTo(store.records());
        assertThat(recovered.health().corruptFramesSkipped()).isZero();
    }

    @Test void validJsonWithSingleFlippedByteIsRejectedButGoodSuffixSurvives() throws Exception {
        var store = open(4096);
        store.append(item(1)); store.append(item(2)); store.append(item(3));
        byte[] data = Files.readAllBytes(first());
        int offset = new String(data, StandardCharsets.ISO_8859_1).indexOf("id2");
        assertThat(offset).isPositive();
        data[offset + 2] ^= 1;
        Files.write(first(), data);
        var replay = open(4096);
        assertThat(replay.records()).containsExactly(item(1), item(3));
        assertThat(replay.health().corruptFramesSkipped()).isEqualTo(1);
        assertThat(replay.health().loadedFrames()).isEqualTo(2);
        replay.compact();
        assertThat(open(4096).records()).containsExactly(item(1), item(3));
    }

    @Test void tornPayloadAndHeaderAreTruncatedBeforeNextAppend() throws Exception {
        var store = open(4096);
        store.append(item(1));
        long goodBytes = Files.size(first());
        store.append(item(2));
        byte[] original = Files.readAllBytes(first());
        for (int length : List.of((int)goodBytes + 4, original.length - 8, original.length - 1)) {
            Files.write(first(), Arrays.copyOf(original, length));
            var recovered = open(4096);
            assertThat(recovered.records()).containsExactly(item(1));
            assertThat(recovered.health().corruptFramesSkipped()).isEqualTo(1);
            assertThat(Files.size(first())).isEqualTo(goodBytes);
            recovered.append(item(3));
            var restarted = open(4096);
            assertThat(restarted.records()).containsExactly(item(1), item(3));
            assertThat(restarted.health().corruptFramesSkipped()).isZero();
        }
    }

    @Test void resynchronizesAfterMalformedLengthAndCountsSeparateTailDamage() throws Exception {
        var store = open(4096);
        store.append(item(1)); int offset = (int)Files.size(first());
        store.append(item(2)); store.append(item(3)); store.append(item(4));
        byte[] data = Files.readAllBytes(first());
        data[offset + 6] = 'x'; data[data.length - 2] ^= 1;
        Files.write(first(), data);
        var replay = open(4096);
        assertThat(replay.records()).containsExactly(item(1), item(3));
        assertThat(replay.health().corruptFramesSkipped()).isEqualTo(2);
    }

    @Test void checkpointWatermarkPreventsStaleSegmentsFromResurrectingOverwrittenValues() throws Exception {
        var store = open(145);
        store.append(item(1)); byte[] stale = Files.readAllBytes(first());
        store.append(item(2));
        var revised = new Item("id1", 3, "work", List.of("changed"), "updated");
        store.append(revised);
        Files.writeString(directory().resolve("snapshot.json.tmp"), "unfinished");
        store.compact();
        assertThat(store.health().segmentCount()).isZero();
        assertThat(store.health().compactionCount()).isOne();
        assertThat(directory().resolve("snapshot.json.tmp")).doesNotExist();
        assertThat(JSON.readTree(directory().resolve("snapshot.json").toFile()).path("records").size()).isEqualTo(2);
        Files.write(first(), stale); // Simulate a crash just after the atomic replace, before unlinking old segments.
        var restarted = open(145);
        assertThat(restarted.records()).containsExactly(item(2), revised);
        restarted.append(item(4));
        assertThat(directory().resolve("seg-000004.wal")).isRegularFile();
        assertThat(open(145).records()).containsExactly(item(2), revised, item(4));
        restarted.compact();
        assertThat(open(145).health().compactionCount()).isEqualTo(2);
    }

    @Test void checkpointDamageFailsClosedRatherThanPretendingToHaveAnEmptyStore() throws Exception {
        var store = open(4096);
        store.append(item(1)); store.compact();
        var snapshot = directory().resolve("snapshot.json");
        Files.writeString(snapshot, Files.readString(snapshot).replace("id1", "id2"));
        assertThatThrownBy(() -> open(4096)).isInstanceOf(IllegalStateException.class).hasMessageNotContaining(root.toString());
    }

    @Test void exportIsByteStableAcrossCheckpointAndRestartAndIncludesActualDigest() throws Exception {
        var store = open(4096);
        store.append(item(4)); store.append(item(1));
        Path export = root.resolve("export.json");
        String hash = store.exportConsistentSnapshot(export);
        byte[] bytes = Files.readAllBytes(export);
        assertThat(hash).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        assertThat(JSON.readValue(bytes, Item[].class)).containsExactly(item(1), item(4));
        store.compact();
        assertThat(open(4096).exportConsistentSnapshot(export)).isEqualTo(hash);
        assertThat(Files.readAllBytes(export)).isEqualTo(bytes);
        assertThatThrownBy(() -> store.exportConsistentSnapshot(first())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void registrySeparatesAccountsNamespacesAndRejectsPathAliases() {
        var registry = new AccountStorageRegistry(root, 4096, false);
        var traces = registry.register("traces", CODEC, 2);
        var eval = registry.register("eval-sets", CODEC, 10);
        assertThat(traces.open(A)).isSameAs(traces.open(A));
        traces.open(A).append(item(1)); traces.open(A).append(item(2)); traces.open(A).append(item(3));
        eval.open(A).append(item(1));
        assertThat(traces.open(A).records()).containsExactly(item(2), item(3));
        assertThat(traces.open(B).records()).isEmpty();
        assertThat(registry.health(B).totalBytes()).isZero();
        assertThat(registry.health(A).loadedFrames()).isEqualTo(4);
        assertThat(registry.health(A).segmentCount()).isEqualTo(2);
        assertThat(registry.health(A).retainedRecords()).isEqualTo(3);
        for (String name : List.of("..", "x/y", "a\\b", "admin.", "a:b", "ADMIN", "con")) {
            assertThatThrownBy(() -> traces.open(name)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> registry.register(name, CODEC, 2)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void twentyFourWritersAndConcurrentReadersAndExportsLoseNoFrames() throws Exception {
        var registry = new AccountStorageRegistry(root, 1024, false);
        var traces = registry.register("traces", CODEC, 2000);
        var ready = new CyclicBarrier(24);
        var futures = new ArrayList<Future<?>>();
        try (var workers = Executors.newFixedThreadPool(24)) {
            for (int worker = 0; worker < 24; worker++) {
                final int id = worker;
                futures.add(workers.submit(() -> {
                    ready.await(20, TimeUnit.SECONDS);
                    var store = traces.open(A);
                    for (int i = 0; i < 20; i++) {
                        int key = id * 20 + i;
                        store.append(item(key));
                        assertThat(store.get("id" + key)).contains(item(key));
                        assertThat(store.query("chat", Set.of("ok"), 0, 5)).hasSizeBetween(1, 5);
                        if (i == 10) {
                            var file = root.resolve("live-" + id + ".json");
                            String hash = store.exportConsistentSnapshot(file);
                            byte[] bytes = Files.readAllBytes(file);
                            assertThat(hash).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
                            assertThat(JSON.readValue(bytes, Item[].class)).contains(item(key)).doesNotHaveDuplicates();
                        }
                    }
                    return null;
                }));
            }
            for (var future : futures) future.get(60, TimeUnit.SECONDS);
        }
        var recovered = open(1024);
        assertThat(recovered.health().loadedFrames()).isEqualTo(480);
        assertThat(recovered.health().corruptFramesSkipped()).isZero();
        assertThat(recovered.records()).hasSize(480).isEqualTo(traces.open(A).records());
        for (int i = 0; i < 480; i++) assertThat(recovered.get("id" + i)).contains(item(i));
    }

    @Test void automaticCheckpointBoundsReplayAndPreservesEqualTimestampOrder() {
        var store = new WalSegmentedStore<>(root, A, "traces", CODEC, 2048, false, 3);
        store.compact();
        assertThat(store.initialized()).isFalse();
        for (int n = 0; n < 257; n++) store.append(new Item("id" + n, 9, "test", List.of(), "ok"));
        assertThat(store.health().compactionCount()).isOne();
        var restarted = new WalSegmentedStore<>(root, A, "traces", CODEC, 2048, false, 3);
        assertThat(restarted.query(null, Set.of(), 0, 10)).extracting(Item::id).containsExactly("id256", "id255", "id254");
        assertThat(restarted.health().loadedFrames()).isOne();
    }

    @Test void aCorruptLengthThatEndsAtTheNextDelimiterCannotSwallowTheGoodFrame() throws Exception {
        var store = open(4096);
        store.append(item(1)); store.append(item(2));
        byte[] data = Files.readAllBytes(first());
        byte[] badLength = String.format(Locale.ROOT, "%08x", data.length - 25).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(badLength, 0, data, 6, badLength.length);
        Files.write(first(), data);
        var replay = open(4096);
        assertThat(replay.records()).containsExactly(item(2));
        assertThat(replay.health().corruptFramesSkipped()).isOne();
    }

    @Test void linksCannotRedirectAnExistingAccountToAnotherDirectory() throws Exception {
        Path outside = Files.createDirectory(root.resolve("outside"));
        try { Files.createSymbolicLink(root.resolve(A), outside); }
        catch (IOException | UnsupportedOperationException unavailable) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symlink creation unavailable");
        }
        assertThatThrownBy(() -> open(4096)).isInstanceOf(IllegalStateException.class);
        try (var entries = Files.list(outside)) { assertThat(entries.count()).isZero(); }
    }
}
