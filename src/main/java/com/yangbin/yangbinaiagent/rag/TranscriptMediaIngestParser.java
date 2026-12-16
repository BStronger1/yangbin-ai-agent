package com.yangbin.yangbinaiagent.rag;

import com.yangbin.yangbinaiagent.rag.MultimodalDocumentParser.ParsedBlock;
import com.yangbin.yangbinaiagent.rag.MultimodalDocumentParser.ParsedDocument;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure Java parser for .srt, .vtt, and .lrc time-coded transcripts plus bounded WAV/MP4 duration metadata. */
public final class TranscriptMediaIngestParser {
    private static final Pattern SRT_TIME = Pattern.compile(
            "(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{1,3})");
    private static final Pattern LRC_LINE = Pattern.compile("\\[(\\d{1,2}):(\\d{2})(?:\\.(\\d{1,3}))?\\](.*)");

    public record Cue(double startSec, double endSec, String text) {
        public String label() {
            return "[" + fmt(startSec) + "-" + fmt(endSec) + "]";
        }

        private static String fmt(double seconds) {
            int total = Math.max(0, (int) Math.floor(seconds));
            return String.format(Locale.ROOT, "%02d:%02d", total / 60, total % 60);
        }
    }

    private TranscriptMediaIngestParser() {}

    public static boolean supports(String filename) {
        if (filename == null || !filename.contains(".")) return false;
        String ext = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return Set.of("srt", "vtt", "lrc").contains(ext);
    }

    public static ParsedDocument parse(String filename, String text) {
        if (filename == null || text == null || text.isBlank()) {
            throw new IllegalArgumentException("字幕或转写文本不能为空");
        }
        String ext = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        List<Cue> cues = switch (ext) {
            case "srt", "vtt" -> parseSrtOrVtt(text);
            case "lrc" -> parseLrc(text);
            default -> throw new IllegalArgumentException("不支持的时间轴转写格式: " + ext);
        };
        if (cues.isEmpty()) throw new IllegalArgumentException("未解析到有效时间戳片段");
        List<ParsedBlock> blocks = new ArrayList<>(cues.size());
        int idx = 1;
        for (Cue cue : cues) {
            String caption = cue.label();
            String body = caption + " " + cue.text();
            String id = String.format(Locale.ROOT, "ts-%d-%d-%d", idx++,
                    Math.max(0, (int) Math.floor(cue.startSec())),
                    Math.max(0, (int) Math.ceil(cue.endSec())));
            blocks.add(new ParsedBlock(id, "text", Math.max(1, idx / 6 + 1), "音视频时间轴转写", caption, body, ""));
        }
        return new ParsedDocument("transcript_" + ext, Math.max(1, (blocks.size() + 5) / 6), blocks, Map.of());
    }

    public static List<Cue> parseSrtOrVtt(String raw) {
        String text = raw.startsWith("\ufeff") ? raw.substring(1) : raw;
        List<Cue> out = new ArrayList<>();
        String[] lines = text.split("\\R");
        int i = 0;
        while (i < lines.length) {
            String line = lines[i].trim();
            if (line.isEmpty() || "WEBVTT".equalsIgnoreCase(line) || line.startsWith("NOTE")) {
                i++;
                continue;
            }
            Matcher m = SRT_TIME.matcher(line);
            if (!m.find()) {
                i++;
                continue;
            }
            double start = toSeconds(m.group(1), m.group(2), m.group(3), m.group(4));
            double end = toSeconds(m.group(5), m.group(6), m.group(7), m.group(8));
            i++;
            StringBuilder body = new StringBuilder();
            while (i < lines.length && !lines[i].trim().isEmpty()) {
                if (body.length() > 0) body.append(' ');
                body.append(lines[i].trim());
                i++;
            }
            String clean = body.toString().replaceAll("<[^>]+>", "").trim();
            if (!clean.isEmpty()) out.add(new Cue(start, Math.max(start, end), clean));
        }
        return List.copyOf(out);
    }

    public static List<Cue> parseLrc(String raw) {
        String text = raw.startsWith("\ufeff") ? raw.substring(1) : raw;
        List<Cue> temp = new ArrayList<>();
        for (String line : text.split("\\R")) {
            Matcher m = LRC_LINE.matcher(line.trim());
            if (!m.matches()) continue;
            int min = Integer.parseInt(m.group(1));
            int sec = Integer.parseInt(m.group(2));
            String msStr = m.group(3) == null ? "0" : m.group(3);
            double frac = Integer.parseInt(msStr) / Math.pow(10, msStr.length());
            double start = min * 60.0 + sec + frac;
            String lyric = m.group(4).trim();
            if (!lyric.isEmpty()) temp.add(new Cue(start, start + 5.0, lyric));
        }
        List<Cue> out = new ArrayList<>(temp.size());
        for (int i = 0; i < temp.size(); i++) {
            Cue c = temp.get(i);
            double end = (i + 1 < temp.size()) ? Math.max(c.startSec(), temp.get(i + 1).startSec()) : c.startSec() + 5.0;
            out.add(new Cue(c.startSec(), end, c.text()));
        }
        return List.copyOf(out);
    }

    /** Inspects bounded PCM WAV duration without decoding full audio samples. */
    public static double inspectWavDurationSeconds(byte[] data) {
        if (data == null || data.length < 44) throw new IllegalArgumentException("WAV 头不完整");
        String riff = new String(data, 0, 4, StandardCharsets.US_ASCII);
        String wave = new String(data, 8, 4, StandardCharsets.US_ASCII);
        if (!"RIFF".equals(riff) || !"WAVE".equals(wave)) throw new IllegalArgumentException("无效 WAV 文件");
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int byteRate = buf.getInt(28);
        int dataSize = buf.getInt(40);
        if (byteRate <= 0 || dataSize < 0) throw new IllegalArgumentException("WAV 采样参数无效");
        return Math.round((dataSize / (double) byteRate) * 100.0) / 100.0;
    }

    private static double toSeconds(String h, String m, String s, String ms) {
        int hours = h == null ? 0 : Integer.parseInt(h);
        int mins = Integer.parseInt(m);
        int secs = Integer.parseInt(s);
        double frac = Integer.parseInt(ms) / 1000.0;
        return hours * 3600.0 + mins * 60.0 + secs + frac;
    }
}
