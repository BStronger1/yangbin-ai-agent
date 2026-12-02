package com.yangbin.yangbinaiagent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.VisionImageProcessor;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;

/** Owner/document scoped assets. Never follows links and never serves arbitrary paths or MIME types. */
final class KnowledgeAssets {
    private final Path root;
    private final ObjectMapper json;
    record Metadata(String mime, int byteCount, String sha256) {}
    KnowledgeAssets(Path root, ObjectMapper json) { this.root = root.toAbsolutePath().normalize(); this.json = json; }

    void save(String owner, String documentId, Map<String, MultimodalDocumentParser.PreviewAsset> assets) throws IOException {
        if (assets.isEmpty()) return;
        Path directory = directory(owner, documentId);
        checked(directory); Files.createDirectories(directory); checked(directory);
        for (var entry : assets.entrySet()) {
            String id = entry.getKey();
            if (!MultimodalDocumentParser.validAssetId(id) || !id.equals(entry.getValue().assetId())) throw new IOException("预览资源标识无效");
            var raw = entry.getValue();
            // Defense in depth: callers cannot persist unvalidated image data even with a custom parser.
            var prepared = new VisionImageProcessor().prepare(raw.bytes(), id, raw.mime());
            byte[] bytes = prepared.bytes();
            atomic(directory.resolve(id + ".bin"), bytes);
            atomic(directory.resolve(id + ".meta.json"), json.writeValueAsBytes(new Metadata(prepared.mime(), bytes.length, digest(bytes))));
        }
    }
    MultimodalDocumentParser.PreviewAsset read(String owner, String documentId, String id) throws IOException {
        if (!MultimodalDocumentParser.validAssetId(id)) throw new FileNotFoundException("预览资源不存在");
        Path directory = directory(owner, documentId);
        Metadata metadata = json.readValue(boundedRead(directory.resolve(id + ".meta.json"), 1024), Metadata.class);
        if (!Set.of("image/png", "image/jpeg").contains(Objects.requireNonNullElse(metadata.mime(), ""))
                || metadata.byteCount() < 1 || metadata.byteCount() > VisionImageProcessor.DEFAULT_MAX_IMAGE_BYTES) throw new IOException("预览资源格式无效");
        byte[] bytes = boundedRead(directory.resolve(id + ".bin"), VisionImageProcessor.DEFAULT_MAX_IMAGE_BYTES);
        if (bytes.length != metadata.byteCount() || !digest(bytes).equals(metadata.sha256())) throw new IOException("预览资源完整性检查失败");
        new VisionImageProcessor().validate(bytes, metadata.mime());
        return new MultimodalDocumentParser.PreviewAsset(id, metadata.mime(), bytes);
    }
    void delete(String owner, String documentId) throws IOException {
        Path directory = directory(owner, documentId);
        checked(directory);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) { checked(path); Files.deleteIfExists(path); }
        }
        // Keep the old empty-root invariant after failed uploads/deletion.
        removeEmpty(directory.getParent()); removeEmpty(directory.getParent().getParent());
    }
    private void removeEmpty(Path path) throws IOException {
        checked(path);
        try { Files.deleteIfExists(path); } catch (DirectoryNotEmptyException ignored) { }
    }
    private Path directory(String owner, String documentId) throws IOException {
        if (!UserContext.validId(owner) || documentId == null || !documentId.matches("(?:blog-)?[a-f0-9-]{36}")) throw new IOException("预览资源路径无效");
        Path result = root.resolve("assets").resolve(owner).resolve(documentId).normalize();
        if (!result.startsWith(root)) throw new IOException("预览资源路径无效");
        return result;
    }
    static void checked(Path input) throws IOException {
        Path absolute = input.toAbsolutePath().normalize(), cursor = absolute.getRoot();
        for (Path part : absolute) {
            cursor = cursor.resolve(part);
            if (!Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) continue;
            var attrs = Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther() || !cursor.toRealPath().equals(cursor)) throw new IOException("知识库路径禁止符号链接");
        }
    }
    private byte[] boundedRead(Path path, int limit) throws IOException {
        checked(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > limit) throw new FileNotFoundException("预览资源不存在");
        try (var channel = Files.newByteChannel(path, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            var buffer = ByteBuffer.allocate(limit + 1);
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) { }
            if (buffer.position() > limit) throw new IOException("预览资源过大");
            return Arrays.copyOf(buffer.array(), buffer.position());
        }
    }
    private void atomic(Path destination, byte[] bytes) throws IOException {
        checked(destination);
        Path temporary = Files.createTempFile(destination.getParent(), "asset-", ".tmp");
        try {
            checked(temporary); Files.write(temporary, bytes, LinkOption.NOFOLLOW_LINKS);
            checked(destination); Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }
    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
