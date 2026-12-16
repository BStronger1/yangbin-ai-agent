package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.VoiceController;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.rag.TranscriptMediaIngestParser;
import com.yangbin.yangbinaiagent.security.PiiGuardService;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.voice.VoiceProperties;
import com.yangbin.yangbinaiagent.voice.VoiceService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class VoiceAndTimestampRagTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UserContext.User USER = new UserContext.User("d".repeat(32), "user");

    @Test
    void parsesSrtVttLrcAndWavMetadataAndGroundsTimestampCitations() {
        String srt = """
                1
                00:01:05,000 --> 00:01:18,500
                Adaptive Cascade achieves 80.83% pass rate with 39.75% lower cost.

                2
                00:01:19,000 --> 00:01:32,000
                Red-team firewall reached 95.65% F1 at 0.36ms P95 latency.
                """;
        var doc = TranscriptMediaIngestParser.parse("talk.srt", srt);
        assertEquals("transcript_srt", doc.parseMode());
        assertEquals(2, doc.blocks().size());
        assertEquals("[01:05-01:18]", doc.blocks().get(0).caption());
        assertTrue(doc.blocks().get(0).blockId().startsWith("ts-1-65-79"));

        String lrc = "[00:12.50]HMMEM episodic-to-semantic consolidation\n[00:25.00]LoCoMo 90.45%\n";
        var lrcDoc = TranscriptMediaIngestParser.parse("notes.lrc", lrc);
        assertEquals(2, lrcDoc.blocks().size());
        assertEquals("[00:12-00:25]", lrcDoc.blocks().get(0).caption());

        // Minimal 44-byte WAV header: 16000 B/s byteRate, 32000 data bytes -> 2.0s.
        byte[] wav = new byte[44];
        System.arraycopy("RIFF".getBytes(), 0, wav, 0, 4);
        System.arraycopy("WAVE".getBytes(), 0, wav, 8, 4);
        ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).putInt(28, 16000).putInt(40, 32000);
        assertEquals(2.0, TranscriptMediaIngestParser.inspectWavDurationSeconds(wav), 1e-4);

        // Verify CitationVerifier works seamlessly over time-coded blocks.
        var chunks = List.of(new CitationVerifier.EvidenceChunk(
                "1", "talk.srt [01:05-01:18]", doc.blocks().get(0).text()));
        var report = new CitationVerifier().verify(
                "Adaptive Cascade achieved 80.83% pass rate [1].", chunks);
        assertEquals(0, report.ungroundedSentences().size());
    }

    @Test
    void voiceGatewayFailsClosedByDefaultAndScrubsPiiWhenEnabled() throws Exception {
        VoiceProperties disabledProps = new VoiceProperties();
        assertFalse(disabledProps.isEnabled());
        var pii = new PiiGuardService();
        pii.setMode("redact");
        pii.setOutboundEnabled(true);
        VoiceService disabledSvc = new VoiceService(disabledProps, pii);

        MockMvc mvcClosed = MockMvcBuilders.standaloneSetup(new VoiceController(disabledSvc)).build();
        mvcClosed.perform(get("/ai/voice/capabilities")).andExpect(status().isUnauthorized());
        UserContext.call(USER, () -> {
            try {
                mvcClosed.perform(post("/ai/voice/speak")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"text\":\"hello\"}"))
                        .andExpect(status().isConflict());
                return null;
            } catch (Exception e) { throw new RuntimeException(e); }
        });

        VoiceProperties openProps = new VoiceProperties();
        openProps.setEnabled(true);
        openProps.setAllowedHosts(List.of("93.184.216.34"));
        VoiceService openSvc = new VoiceService(openProps, pii);

        assertThrows(IllegalArgumentException.class, () -> UserContext.call(USER,
                () -> openSvc.prepareSpeech("hello", "https://localhost:8443/v1", "redact")));
        assertThrows(IllegalArgumentException.class, () -> UserContext.call(USER,
                () -> openSvc.prepareSpeech("hello", "https://1.1.1.1/v1", "redact")));

        var ok = UserContext.call(USER,
                () -> openSvc.prepareSpeech("联系邮箱 test.user@example.com 请查阅 [01:05-01:18]",
                        "https://93.184.216.34/v1/audio", "redact"));
        assertEquals("READY", ok.get("status"));
        assertFalse(String.valueOf(ok.get("sanitizedText")).contains("test.user@example.com"));

        Path fixture = Path.of("target/v110-f03-fixture.json");
        Files.createDirectories(fixture.getParent());
        Files.writeString(fixture, JSON.writeValueAsString(Map.of(
                "capabilities", disabledSvc.capabilities(),
                "searchResult", List.of(Map.of(
                        "source", "talk.srt",
                        "score", 0.94,
                        "modality", "text",
                        "caption", "[01:05-01:18]",
                        "sectionHeading", "音视频时间轴转写",
                        "content", "[01:05-01:18] Adaptive Cascade achieves 80.83% pass rate with 39.75% lower cost.",
                        "retrievalMode", "hybrid_rrf_rerank"
                ))
        )));
    }
}
