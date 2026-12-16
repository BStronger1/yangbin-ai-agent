package com.yangbin.yangbinaiagent.rag;

import com.yangbin.yangbinaiagent.rag.CitationVerifier.EvidenceChunk;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Test-only standard I/O bridge. The Python driver sends no labels to the verifier. */
public final class ClaimGroundingProbe {
    public static void main(String[] args) throws Exception {
        var verifier = new ClaimGroundingVerifier(new CitationVerifier());
        var reader = new BufferedReader(new InputStreamReader(System.in, UTF_8));
        for (String line; (line = reader.readLine()) != null;) {
            var fields = Arrays.stream(line.split("\t", -1))
                    .map(s -> new String(Base64.getDecoder().decode(s), UTF_8)).toList();
            var docs = new ArrayList<EvidenceChunk>();
            for (int i = 1; i < fields.size(); i++) docs.add(new EvidenceChunk("c" + i, "doc" + i, fields.get(i)));
            long start = System.nanoTime();
            var report = verifier.verify(fields.getFirst(), docs);
            long elapsed = System.nanoTime() - start;
            var statuses = report.claims().stream().map(c -> c.status().name()).toList();
            var conflicts = report.crossDocumentContradictions().stream().map(ClaimGroundingVerifier.SourceContradiction::kind).toList();
            System.out.println(elapsed + "\t" + String.join(",", statuses) + "\t" + String.join(",", conflicts));
        }
    }
}
