package com.yangbin.yangbinaiagent.work;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** JDK-only image validation and bounded, metadata-free input for vision models. */
public final class VisionImageProcessor {
    public static final int DEFAULT_MAX_DIMENSION = 1280;
    public static final int DEFAULT_MAX_IMAGE_BYTES = 512 * 1024;
    public static final long MAX_PIXELS = 20_000_000L;
    private static final int MAX_EXIF_SCAN_BYTES = 1024 * 1024;
    private static final int MAX_JPEG_HEADER_SEGMENTS = 256;
    private static final int MAX_EXIF_IFD_ENTRIES = 512;
    private static final float[] JPEG_QUALITIES = {.90f, .80f, .70f, .60f, .50f, .40f};
    private final int maxDimension;
    private final int maxImageBytes;

    public VisionImageProcessor() {
        this(DEFAULT_MAX_DIMENSION, DEFAULT_MAX_IMAGE_BYTES);
    }

    public VisionImageProcessor(int maxDimension, int maxImageBytes) {
        if (maxDimension < 1 || maxImageBytes < 1) {
            throw new IllegalArgumentException("图片尺寸和字节预算必须为正数");
        }
        this.maxDimension = maxDimension;
        this.maxImageBytes = maxImageBytes;
    }

    public record PreparedImage(String id, String name, String mime, byte[] bytes,
            int originalWidth, int originalHeight, int width, int height,
            boolean resized, int estimatedVisionTokens, long preprocessMs) {
        public PreparedImage {
            id = Objects.requireNonNullElse(id, "");
            name = Objects.requireNonNullElse(name, "图片");
            mime = Objects.requireNonNull(mime, "mime");
            bytes = Objects.requireNonNull(bytes, "bytes").clone();
        }

        @Override public byte[] bytes() { return bytes.clone(); }

        @Override public String toString() {
            return "PreparedImage[id=" + id + ", name=" + name + ", mime=" + mime
                    + ", byteCount=" + bytes.length + ", originalWidth=" + originalWidth
                    + ", originalHeight=" + originalHeight + ", width=" + width
                    + ", height=" + height + ", resized=" + resized
                    + ", estimatedVisionTokens=" + estimatedVisionTokens
                    + ", preprocessMs=" + preprocessMs + "]";
        }
    }

    /** Decode as well as inspect the header, without changing the persisted original. */
    public void validate(byte[] bytes, String mime) throws IOException {
        BufferedImage image = decode(bytes, mime);
        image.flush();
    }

    public PreparedImage prepare(byte[] bytes, String name, String mime) throws IOException {
        return prepare("", bytes, name, mime);
    }

    public PreparedImage prepare(String id, byte[] bytes, String name, String mime) throws IOException {
        long started = System.nanoTime();
        BufferedImage original = decode(bytes, mime);
        BufferedImage oriented = original;
        BufferedImage current = null;
        try {
            int originalWidth = original.getWidth(), originalHeight = original.getHeight();
            boolean sourcePng = "image/png".equalsIgnoreCase(mime);
            if (!sourcePng) oriented = orient(original, jpegOrientation(bytes));
            int orientedWidth = oriented.getWidth(), orientedHeight = oriented.getHeight();
            double scale = Math.min(1d, (double) maxDimension / Math.max(orientedWidth, orientedHeight));
            int width = scaled(orientedWidth, scale), height = scaled(orientedHeight, scale);
            // Always redraw, including unchanged dimensions: no source metadata is written back.
            current = redraw(oriented, width, height, oriented.getColorModel().hasAlpha());
            boolean transparent = hasTransparency(current);
            if (!transparent && current.getColorModel().hasAlpha()) {
                BufferedImage opaque = redraw(current, width, height, false);
                current.flush();
                current = opaque;
            }
            while (true) {
                // Preserve lossless screenshots whenever their redrawn PNG fits the budget.
                String outputMime = sourcePng ? "image/png" : "image/jpeg";
                byte[] encoded = sourcePng ? encode(current, true, 1f) : null;
                if (!sourcePng || !transparent && encoded.length > maxImageBytes) {
                    outputMime = "image/jpeg";
                    for (float quality : JPEG_QUALITIES) {
                        encoded = encode(current, false, quality);
                        if (encoded.length <= maxImageBytes) break;
                    }
                }
                if (encoded.length <= maxImageBytes) {
                    return new PreparedImage(id, name, outputMime, encoded, originalWidth, originalHeight,
                            width, height, width != orientedWidth || height != orientedHeight,
                            estimatedVisionTokens(width, height),
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                }
                if (width == 1 && height == 1) {
                    throw new IllegalArgumentException("图片字节预算过小，无法生成有效图片");
                }
                // PNG has no lossy quality setting; both formats can reduce dimensions until bounded.
                double factor = Math.max(.25d, Math.min(.85d,
                        Math.sqrt((double) maxImageBytes / encoded.length) * .9d));
                scale *= factor;
                int nextWidth = scaled(orientedWidth, scale), nextHeight = scaled(orientedHeight, scale);
                // Rounded one-pixel edges are allowed; the other edge must still make progress.
                if (nextWidth == width && nextHeight == height) {
                    scale = (double) (Math.max(width, height) - 1) / Math.max(orientedWidth, orientedHeight);
                    nextWidth = scaled(orientedWidth, scale);
                    nextHeight = scaled(orientedHeight, scale);
                }
                BufferedImage smaller = redraw(oriented, nextWidth, nextHeight, transparent);
                current.flush();
                current = smaller;
                width = nextWidth;
                height = nextHeight;
            }
        } finally {
            original.flush();
            if (oriented != original) oriented.flush();
            if (current != null) current.flush();
        }
    }

    public static int estimatedVisionTokens(int width, int height) {
        if (width < 1 || height < 1 || (long) width * height > MAX_PIXELS) {
            throw new IllegalArgumentException("图片尺寸无效");
        }
        long tiles = ((width + 511L) / 512L) * ((height + 511L) / 512L);
        return Math.toIntExact(tiles * 170L + 85L);
    }

    private static int scaled(int original, double scale) {
        return Math.max(1, (int) Math.round(original * scale));
    }

    /** Only inspect bounded header segments and the primary TIFF IFD; never follow arbitrary offsets. */
    private static int jpegOrientation(byte[] bytes) {
        int limit = Math.min(bytes.length, MAX_EXIF_SCAN_BYTES);
        int position = 2;
        for (int segment = 0; segment < MAX_JPEG_HEADER_SEGMENTS && position < limit; segment++) {
            if ((bytes[position++] & 255) != 0xff) return 1;
            while (position < limit && (bytes[position] & 255) == 0xff) position++;
            if (position >= limit) return 1;
            int marker = bytes[position++] & 255;
            if (marker == 0xda || marker == 0xd9 || marker == 0) return 1;
            if (marker == 0xd8 || marker == 1 || marker >= 0xd0 && marker <= 0xd7) continue;
            if (limit - position < 2) return 1;
            int length = unsignedShort(bytes, position, false);
            if (length < 2 || length > limit - position) return 1;
            int payload = position + 2, end = position + length;
            if (marker == 0xe1 && end - payload >= 6
                    && bytes[payload] == 'E' && bytes[payload + 1] == 'x'
                    && bytes[payload + 2] == 'i' && bytes[payload + 3] == 'f'
                    && bytes[payload + 4] == 0 && bytes[payload + 5] == 0) {
                return tiffOrientation(bytes, payload + 6, end);
            }
            position = end;
        }
        return 1;
    }

    private static int tiffOrientation(byte[] bytes, int start, int end) {
        if (end - start < 8) return 1;
        boolean little = bytes[start] == 'I' && bytes[start + 1] == 'I';
        if (!little && !(bytes[start] == 'M' && bytes[start + 1] == 'M')) return 1;
        if (unsignedShort(bytes, start + 2, little) != 42) return 1;
        long offset = unsignedInt(bytes, start + 4, little);
        if (offset < 8 || offset > end - start - 2L) return 1;
        int ifd = start + (int) offset;
        int entries = unsignedShort(bytes, ifd, little);
        if (entries > MAX_EXIF_IFD_ENTRIES || entries > (end - ifd - 2) / 12) return 1;
        for (int index = 0; index < entries; index++) {
            int entry = ifd + 2 + index * 12;
            if (unsignedShort(bytes, entry, little) != 0x0112) continue;
            // Orientation is one inline SHORT, not a pointer or a variable-size allocation.
            if (unsignedShort(bytes, entry + 2, little) != 3
                    || unsignedInt(bytes, entry + 4, little) != 1) return 1;
            int orientation = unsignedShort(bytes, entry + 8, little);
            return orientation >= 1 && orientation <= 8 ? orientation : 1;
        }
        return 1;
    }

    private static int unsignedShort(byte[] bytes, int offset, boolean little) {
        int first = bytes[offset] & 255, second = bytes[offset + 1] & 255;
        return little ? first | second << 8 : first << 8 | second;
    }

    private static long unsignedInt(byte[] bytes, int offset, boolean little) {
        long first = unsignedShort(bytes, offset, little), second = unsignedShort(bytes, offset + 2, little);
        return little ? first | second << 16 : first << 16 | second;
    }

    private static BufferedImage orient(BufferedImage source, int orientation) {
        if (orientation == 1) return source;
        int width = source.getWidth(), height = source.getHeight();
        boolean swapped = orientation >= 5;
        var result = new BufferedImage(swapped ? height : width, swapped ? width : height,
                source.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        AffineTransform transform = switch (orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, width, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, width, height);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, height);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, height, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, height, width);
            case 8 -> new AffineTransform(0, -1, 1, 0, 0, width);
            default -> throw new IllegalArgumentException("图片方向无效");
        };
        Graphics2D graphics = result.createGraphics();
        try {
            graphics.setComposite(AlphaComposite.Src);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            graphics.drawImage(source, transform, null);
        } finally {
            graphics.dispose();
        }
        return result;
    }

    private static BufferedImage decode(byte[] bytes, String mime) throws IOException {
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("图片不能为空");
        String declared = Objects.requireNonNullElse(mime, "").toLowerCase(Locale.ROOT);
        boolean png = bytes.length >= 8 && (bytes[0] & 255) == 137 && bytes[1] == 80
                && bytes[2] == 78 && bytes[3] == 71 && bytes[4] == 13 && bytes[5] == 10
                && bytes[6] == 26 && bytes[7] == 10;
        boolean jpeg = bytes.length >= 3 && (bytes[0] & 255) == 255
                && (bytes[1] & 255) == 216 && (bytes[2] & 255) == 255;
        if (!(png && "image/png".equals(declared) || jpeg && "image/jpeg".equals(declared))) {
            throw new IllegalArgumentException("图片实际格式与文件类型不一致，仅支持 PNG 或 JPEG");
        }
        try (var in = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw new IllegalArgumentException("图片格式无法识别");
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!(png && "png".equals(format) || jpeg && ("jpeg".equals(format) || "jpg".equals(format)))) {
                    throw new IllegalArgumentException("图片格式无法识别");
                }
                int width = reader.getWidth(0), height = reader.getHeight(0);
                // This check must precede read(): hostile dimensions must never allocate decoded pixels.
                if (width < 1 || height < 1 || (long) width * height > MAX_PIXELS) {
                    throw new IllegalArgumentException("图片尺寸须在2000万像素以内");
                }
                BufferedImage decoded = reader.read(0);
                if (decoded == null || decoded.getWidth() != width || decoded.getHeight() != height) {
                    if (decoded != null) decoded.flush();
                    throw new IllegalArgumentException("图片无法读取");
                }
                return decoded;
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("图片无法读取，请使用未损坏的 PNG 或 JPEG", e);
        }
    }

    private static BufferedImage redraw(BufferedImage source, int width, int height, boolean alpha) {
        var result = new BufferedImage(width, height, alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = result.createGraphics();
        try {
            graphics.setComposite(AlphaComposite.Src);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.setRenderingHint(RenderingHints.KEY_ALPHA_INTERPOLATION, RenderingHints.VALUE_ALPHA_INTERPOLATION_QUALITY);
            graphics.drawImage(source, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return result;
    }

    private static boolean hasTransparency(BufferedImage image) {
        if (!image.getColorModel().hasAlpha()) return false;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if ((image.getRGB(x, y) >>> 24) != 255) return true;
            }
        }
        return false;
    }

    private static byte[] encode(BufferedImage image, boolean png, float quality) throws IOException {
        var writers = ImageIO.getImageWritersByFormatName(png ? "png" : "jpeg");
        if (!writers.hasNext()) throw new IOException("图片编码器不可用");
        var writer = writers.next();
        try (var output = new ByteArrayOutputStream(); var stream = new MemoryCacheImageOutputStream(output)) {
            writer.setOutput(stream);
            ImageWriteParam parameters = writer.getDefaultWriteParam();
            if (!png) {
                parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                parameters.setCompressionQuality(quality);
            }
            writer.write(null, new IIOImage(image, null, null), parameters);
            stream.flush();
            return output.toByteArray();
        } finally {
            writer.dispose();
        }
    }
}
