package com.yangbin.yangbinaiagent.work;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class VisionImageOrientationTest {
    private static final int WIDTH = 96, HEIGHT = 64;
    private static final Color[] COLORS = {
            new Color(220, 25, 35), new Color(30, 190, 55),
            new Color(30, 65, 220), new Color(225, 200, 25)
    };
    // Expected top-left, top-right, bottom-left and bottom-right source quadrant indices.
    private static final int[][] QUADRANTS = {
            {}, {0, 1, 2, 3}, {1, 0, 3, 2}, {3, 2, 1, 0}, {2, 3, 0, 1},
            {0, 2, 1, 3}, {2, 0, 3, 1}, {3, 1, 2, 0}, {1, 3, 0, 2}
    };

    static Stream<Arguments> orientations() {
        return IntStream.rangeClosed(1, 8).boxed().flatMap(orientation -> Stream.of(
                Arguments.of(orientation, ByteOrder.LITTLE_ENDIAN),
                Arguments.of(orientation, ByteOrder.BIG_ENDIAN)));
    }

    @ParameterizedTest(name = "orientation={0}, TIFF={1}")
    @MethodSource("orientations")
    void normalizesAllEightPixelDirectionsAndRemovesExif(int orientation, ByteOrder order) throws Exception {
        byte[] input = jpegWithOrientation(orientation, order);
        byte[] unchanged = input.clone();
        assertThat(hasExifSignature(input)).isTrue();

        var prepared = new VisionImageProcessor().prepare("phone", input, "phone.jpg", "image/jpeg");

        assertThat(prepared.originalWidth()).isEqualTo(WIDTH);
        assertThat(prepared.originalHeight()).isEqualTo(HEIGHT);
        assertThat(prepared.width()).isEqualTo(orientation >= 5 ? HEIGHT : WIDTH);
        assertThat(prepared.height()).isEqualTo(orientation >= 5 ? WIDTH : HEIGHT);
        assertThat(prepared.resized()).as("orientation alone is not resizing").isFalse();
        assertThat(prepared.mime()).isEqualTo("image/jpeg");
        assertThat(hasExifSignature(prepared.bytes())).isFalse();
        assertThat(input).containsExactly(unchanged);
        assertQuadrants(prepared.bytes(), orientation);
    }

    @Test
    void scalesUsingUprightDimensionsAndRetainsOriginalFileDimensions() throws Exception {
        var prepared = new VisionImageProcessor(48, 512 * 1024)
                .prepare(jpegWithOrientation(6, ByteOrder.LITTLE_ENDIAN), "phone.jpg", "image/jpeg");

        assertThat(prepared.originalWidth()).isEqualTo(96);
        assertThat(prepared.originalHeight()).isEqualTo(64);
        assertThat(prepared.width()).isEqualTo(32);
        assertThat(prepared.height()).isEqualTo(48);
        assertThat(prepared.resized()).isTrue();
        assertQuadrants(prepared.bytes(), 6);
    }

    @Test
    void ignoresInvalidUnsignedOffsetsEntryCountsTypesAndOrientationValues() throws Exception {
        byte[] offset = jpegWithOrientation(6, ByteOrder.LITTLE_ENDIAN);
        Arrays.fill(offset, 16, 20, (byte) 0xff); // TIFF IFD offset = unsigned 0xffffffff.
        byte[] entries = jpegWithOrientation(6, ByteOrder.LITTLE_ENDIAN);
        entries[20] = (byte) 0xff;
        entries[21] = (byte) 0xff;
        byte[] type = jpegWithOrientation(6, ByteOrder.LITTLE_ENDIAN);
        type[24] = 4; // LONG is not the required single inline SHORT.
        for (byte[] input : new byte[][] {offset, entries, type,
                jpegWithOrientation(0, ByteOrder.LITTLE_ENDIAN),
                jpegWithOrientation(9, ByteOrder.BIG_ENDIAN)}) {
            var prepared = new VisionImageProcessor().prepare(input, "phone.jpg", "image/jpeg");
            assertThat(prepared.width()).isEqualTo(WIDTH);
            assertThat(prepared.height()).isEqualTo(HEIGHT);
            assertThat(prepared.resized()).isFalse();
            assertThat(hasExifSignature(prepared.bytes())).isFalse();
            assertQuadrants(prepared.bytes(), 1);
        }
    }

    private static byte[] jpegWithOrientation(int orientation, ByteOrder order) throws Exception {
        var source = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        var graphics = source.createGraphics();
        try {
            for (int quadrant = 0; quadrant < 4; quadrant++) {
                graphics.setColor(COLORS[quadrant]);
                graphics.fillRect(quadrant % 2 * WIDTH / 2, quadrant / 2 * HEIGHT / 2, WIDTH / 2, HEIGHT / 2);
            }
        } finally {
            graphics.dispose();
        }
        var encoded = new ByteArrayOutputStream();
        assertThat(ImageIO.write(source, "jpeg", encoded)).isTrue();
        source.flush();

        // APP1 payload: Exif\0\0 + TIFF header + one 12-byte IFD entry + null next-IFD offset.
        var exif = ByteBuffer.allocate(36).order(ByteOrder.BIG_ENDIAN);
        exif.putShort((short) 0xffe1).putShort((short) 34);
        exif.put(new byte[] {'E', 'x', 'i', 'f', 0, 0});
        exif.order(order).put((byte) (order == ByteOrder.LITTLE_ENDIAN ? 'I' : 'M'));
        exif.put((byte) (order == ByteOrder.LITTLE_ENDIAN ? 'I' : 'M'));
        exif.putShort((short) 42).putInt(8).putShort((short) 1);
        exif.putShort((short) 0x0112).putShort((short) 3).putInt(1);
        exif.putShort((short) orientation).putShort((short) 0).putInt(0);

        byte[] jpeg = encoded.toByteArray();
        var result = new ByteArrayOutputStream();
        result.write(jpeg, 0, 2); // Preserve SOI, then add a real APP1 segment before JFIF.
        result.writeBytes(exif.array());
        result.write(jpeg, 2, jpeg.length - 2);
        return result.toByteArray();
    }

    private static void assertQuadrants(byte[] bytes, int orientation) throws Exception {
        BufferedImage output = ImageIO.read(new ByteArrayInputStream(bytes));
        assertThat(output).isNotNull();
        try {
            for (int quadrant = 0; quadrant < 4; quadrant++) {
                int x = (quadrant % 2 * 2 + 1) * output.getWidth() / 4;
                int y = (quadrant / 2 * 2 + 1) * output.getHeight() / 4;
                Color actual = new Color(output.getRGB(x, y));
                Color expected = COLORS[QUADRANTS[orientation][quadrant]];
                // JPEG is lossy; sample far inside each color block, away from chroma boundaries.
                assertThat(Math.abs(actual.getRed() - expected.getRed())).as("quadrant %s red", quadrant).isLessThanOrEqualTo(20);
                assertThat(Math.abs(actual.getGreen() - expected.getGreen())).as("quadrant %s green", quadrant).isLessThanOrEqualTo(20);
                assertThat(Math.abs(actual.getBlue() - expected.getBlue())).as("quadrant %s blue", quadrant).isLessThanOrEqualTo(20);
            }
        } finally {
            output.flush();
        }
    }

    private static boolean hasExifSignature(byte[] bytes) {
        for (int index = 0; index <= bytes.length - 6; index++) {
            if (bytes[index] == 'E' && bytes[index + 1] == 'x' && bytes[index + 2] == 'i'
                    && bytes[index + 3] == 'f' && bytes[index + 4] == 0 && bytes[index + 5] == 0) return true;
        }
        return false;
    }
}
