package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.VisionImageProcessor;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.*;

/** Account-scoped, bounded store of redrawn PNG/JPEG images, never originals. */
public final class CodingImages {
    public static final int MAX_UPLOAD_BYTES = 1024 * 1024;
    public static final int MAX_IMAGES = 100;
    public static final long MAX_OWNER_BYTES = 32L * 1024 * 1024;
    private final Path root;
    private final ObjectMapper json;
    private final VisionImageProcessor processor = new VisionImageProcessor();
    public CodingImages(ObjectMapper json, Path root) { this.json = json; this.root = root.toAbsolutePath().normalize(); }

    public synchronized CodingImageRef upload(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty() || file.getSize() > MAX_UPLOAD_BYTES)
            throw new IllegalArgumentException("截图须为不超过 1 MB 的 PNG/JPG");
        String mime = Objects.toString(file.getContentType(), "").toLowerCase(Locale.ROOT);
        if (!Set.of("image/png", "image/jpeg").contains(mime)) throw new IllegalArgumentException("仅支持 PNG/JPG 截图");
        byte[] bytes;
        try (var input = file.getInputStream()) { bytes = input.readNBytes(MAX_UPLOAD_BYTES + 1); }
        if (bytes.length == 0 || bytes.length > MAX_UPLOAD_BYTES) throw new IllegalArgumentException("截图须不超过 1 MB");
        String id = UUID.randomUUID().toString();
        var image = processor.prepare(id, bytes, safeName(file.getOriginalFilename()), mime);
        Path directory = directory(true);
        long count, total;
        try (var files = Files.list(directory)) {
            var stored = files.toList(); count = stored.stream().filter(p -> p.getFileName().toString().endsWith(".bin")).count();
            total = 0;
            for (Path path : stored) { checkPath(path); if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) total += Files.size(path); }
        }
        if (count >= MAX_IMAGES || total + image.bytes().length + 2048 > MAX_OWNER_BYTES)
            throw new IllegalStateException("本账号截图存储已达上限");
        var ref = new CodingImageRef(id, image.name(), image.mime(), image.width(), image.height(), image.estimatedVisionTokens(), Instant.now().toString(), null);
        Path content = directory.resolve(id + ".bin"), metadata = directory.resolve(id + ".meta.json");
        boolean saved = false;
        try {
            atomicWrite(content, image.bytes());
            atomicWrite(metadata, json.writeValueAsBytes(ref));
            saved = true;
        } finally { if (!saved) { Files.deleteIfExists(content); Files.deleteIfExists(metadata); } }
        return ref;
    }

    public record Content(CodingImageRef ref, byte[] bytes) {
        public Content { bytes = bytes.clone(); }
        @Override public byte[] bytes() { return bytes.clone(); }
        @Override public String toString() { return "CodingImageContent[id=" + ref.id() + ", byteCount=" + bytes.length + "]"; }
    }
    public synchronized Content content(String id) throws IOException {
        requireId(id);
        Path directory = directory(false), data = directory.resolve(id + ".bin"), meta = directory.resolve(id + ".meta.json");
        checkPath(data); checkPath(meta);
        if (!Files.isRegularFile(data, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(meta, LinkOption.NOFOLLOW_LINKS))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "截图不存在");
        if (Files.size(data) > VisionImageProcessor.DEFAULT_MAX_IMAGE_BYTES || Files.size(meta) > 4096)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "截图不可用");
        CodingImageRef ref;
        byte[] bytes;
        try (var in = Files.newInputStream(meta, LinkOption.NOFOLLOW_LINKS)) { ref = json.readValue(in, CodingImageRef.class); }
        try (var in = Files.newInputStream(data, LinkOption.NOFOLLOW_LINKS)) { bytes = in.readNBytes(VisionImageProcessor.DEFAULT_MAX_IMAGE_BYTES + 1); }
        if (!id.equals(ref.id()) || !Set.of("image/png", "image/jpeg").contains(Objects.toString(ref.mime(), ""))
                || bytes.length > VisionImageProcessor.DEFAULT_MAX_IMAGE_BYTES)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "截图不可用");
        processor.validate(bytes, ref.mime());
        return new Content(ref, bytes);
    }
    public VisionImageProcessor.PreparedImage prepared(String id) throws IOException {
        var content = content(id);
        return processor.prepare(id, content.bytes(), content.ref().name(), content.ref().mime());
    }
    public static List<String> validateIds(List<String> ids) {
        if (ids == null) return List.of();
        if (ids.size() > 3 || ids.stream().distinct().count() != ids.size()) throw new IllegalArgumentException("最多附加 3 张不同截图");
        for (String id : ids) requireId(id);
        return List.copyOf(ids);
    }
    private Path directory(boolean create) throws IOException {
        Path path = root.resolve(UserContext.current().id()).resolve("images");
        checkPath(path);
        if (create) { Files.createDirectories(path); checkPath(path); }
        return path;
    }
    private static void requireId(String id) {
        if (id == null || !id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
            throw new IllegalArgumentException("截图标识无效");
    }
    private static String safeName(String name) {
        String value = Objects.toString(name, "截图").replace('\\', '/');
        value = value.substring(value.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "").strip();
        return value.isBlank() ? "截图" : value.substring(0, Math.min(value.length(), 100));
    }
    private static void checkPath(Path path) throws IOException {
        Path part = path.getRoot();
        for (Path component : path) {
            part = part.resolve(component);
            if (Files.isSymbolicLink(part)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "截图路径不可用");
            if (Files.exists(part, LinkOption.NOFOLLOW_LINKS) && Files.readAttributes(part, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther())
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "截图路径不可用");
        }
    }
    private static void atomicWrite(Path target, byte[] bytes) throws IOException {
        checkPath(target);
        Path temporary = Files.createTempFile(target.getParent(), ".image-", ".tmp");
        try {
            try (var output = java.nio.channels.FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                var buffer = java.nio.ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) output.write(buffer); output.force(true);
            }
            checkPath(target); Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temporary); }
    }
}
