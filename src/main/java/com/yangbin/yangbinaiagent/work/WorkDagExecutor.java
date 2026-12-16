package com.yangbin.yangbinaiagent.work;

import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import java.util.List;
import java.util.Map;

/** Injectable role boundary. The orchestrator always runs verification itself without a model. */
@FunctionalInterface
public interface WorkDagExecutor {
    Result execute(Context context) throws Exception;
    record Context(String ownerId, String runId, String prompt, WorkDagNode node,
                   Map<String, Result> upstream, List<CitationVerifier.EvidenceChunk> evidence,
                   CitationVerifier.Report verification, String draft) {
        public Context { upstream = Map.copyOf(upstream); evidence = List.copyOf(evidence); }
    }
    record Result(String output, List<CitationVerifier.EvidenceChunk> evidence) {
        public Result { evidence = evidence == null ? List.of() : List.copyOf(evidence); }
        public Result(String output) { this(output, List.of()); }
    }
}
