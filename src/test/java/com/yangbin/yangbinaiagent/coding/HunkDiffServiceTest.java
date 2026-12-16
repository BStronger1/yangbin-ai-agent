package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

import static com.yangbin.yangbinaiagent.coding.HunkDiffService.parseUnifiedDiffHunks;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class HunkDiffServiceTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final UserContext.User alice = new UserContext.User("a".repeat(32), "user");
    private final AgentEventBus bus = new AgentEventBus();
    private final String key = UUID.randomUUID().toString();
    private CodingService coding;
    private CodingHunkController controller;
    private HunkDiffService service;
    private MockMvc mvc;
    private String project, url;
    private static final String FIRST = "--- a/x\n+++ b/x\n@@ -1 +1 @@\n-old\n+new\n";
    private static final String PATCH = FIRST + "@@ -2,0 +3 @@\n+extra\n@@ -4 +4,0 @@ tail\n-last\n"
            + "--- a/y\n+++ b/y\n@@ -1,2 +1,2 @@\n context\n-before\n+after\n";
    private static final List<String> IDS = parseUnifiedDiffHunks(PATCH).stream().map(HunkDiffService.Hunk::hunkId).toList();
    @BeforeEach void init() throws Exception {
        coding = new CodingService(json, null, dir.toString(), false);
        try (var user = UserContext.open(alice)) { project = coding.createProject(new CodingService.ProjectInput("review")).id(); }
        service = new HunkDiffService(coding, bus);
        controller = new CodingHunkController(service, json);
        mvc = MockMvcBuilders.standaloneSetup(controller).addFilters(new InternalApiTokenFilter(key)).build();
        url = "/api/ai/coding/projects/" + project + "/hunks/";
    }
    @AfterEach void close() { coding.close(); }
    private MockHttpServletRequestBuilder request(String op, Object body) throws Exception {
        return post(url + op).contextPath("/api").contentType("application/json").content(json.writeValueAsBytes(body));
    }
    private MockHttpServletRequestBuilder as(String op, Object body, String owner) throws Exception {
        return request(op,body).header("X-Internal-Token", key).header("X-User-Id", owner).header("X-User-Role", "user");
    }
    private HunkDiffService.Preview preview(List<String> ids, Map<String,String> contents, Map<String,String> hashes) throws Exception {
        try (var user = UserContext.open(alice)) {
            return service.preview(project, new HunkDiffService.Input(PATCH,null,null,ids,contents,hashes));
        }
    }
    @Test void multiFileAndCrossRuntimeIds() {
        var hunks = parseUnifiedDiffHunks(PATCH);
        assertThat(hunks).hasSize(4);
        assertThat(IDS.getFirst()).isEqualTo("x#0:2b148675");
        assertThat(hunks.get(2).riskFlags()).containsExactly("PURE_DELETE");
        assertThat(hunks.getLast().filePath()).isEqualTo("y");
        assertThat(parseUnifiedDiffHunks(PATCH.replace("\n", "\r\n"))).isEqualTo(hunks);
    }
    @Test void selectedPatchAndDigest() throws Exception {
        var result = preview(List.of(IDS.getFirst()), null, null);
        assertThat(result.patch()).isEqualTo(FIRST);
        assertThat(result.selectedCount()).isOne(); assertThat(result.skippedCount()).isEqualTo(3);
        assertThat(result.sha256()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(FIRST.getBytes(UTF_8))));
    }
    @Test void skipInsertionRebasesLaterDeletion() throws Exception {
        var patch = preview(List.of(IDS.get(2)), null, null).patch();
        assertThat(patch).isEqualTo("--- a/x\n+++ b/x\n@@ -4 +3,0 @@ tail\n-last\n");
        assertThat(parseUnifiedDiffHunks(patch)).hasSize(1);
    }
    @Test void fullSelectionKeepsSourceOrder() throws Exception {
        assertThat(preview(IDS.reversed(), Map.of("x","old\nkeep\nkeep\nlast\n","y","context\nbefore\n"),null).patch()).isEqualTo(PATCH);
    }
    @Test void emptySelection() throws Exception { assertThat(preview(List.of(),null,null).patch()).isEmpty(); }
    @Test void staleIdOrDuplicate() throws Exception {
        assertThat(preview(List.of("gone"),null,null).conflict()).isTrue();
        assertThatThrownBy(() -> preview(List.of("a","a"),null,null)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void wrongContextVoidsWholePreview() throws Exception {
        var p = preview(List.of(IDS.getFirst(), IDS.getLast()),Map.of("x","old\n","y","different\nbefore\n"),null);
        assertThat(p.conflictHunkIds()).containsExactly(IDS.getLast()); assertThat(p.patch()).isEmpty(); assertThat(p.sha256()).isNull();
    }
    @Test void driftOutsideRange() throws Exception {
        assertThat(preview(List.of(IDS.getFirst()),Map.of("x","old\nother\n"),Map.of("x","0".repeat(64))).conflict()).isTrue();
    }
    @Test void protectedAndTraversal() {
        for (String path : List.of(".env",".GIT/config","../bad","C:/temp","a\\b","p/private.key",".yangbin-policy.json","x/CON"))
            assertThatThrownBy(() -> parseUnifiedDiffHunks(FIRST.replace("/x","/"+path))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void malformedCountsOverlapsAndRenames() {
        for (String patch : List.of(FIRST.replace("-1 ","-1,2 "), FIRST.replace("b/x","b/y"),FIRST+FIRST, PATCH.replace("-4 +4","-1 +1")))
            assertThatThrownBy(() -> parseUnifiedDiffHunks(patch)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void anonymousAndDevelopmentAdminAreDenied() throws Exception {
        for (var client : List.of(mvc, MockMvcBuilders.standaloneSetup(controller).build(),
                MockMvcBuilders.standaloneSetup(controller).addFilters(new InternalApiTokenFilter("")).build()))
            for (String op : List.of("parse","preview")) client.perform(request(op,Map.of("diffText",FIRST))).andExpect(status().isUnauthorized());
    }
    @Test void accountIsolationBeforeParsing() throws Exception {
        for (String op : List.of("parse","preview")) mvc.perform(as(op,Map.of("diffText","invalid"),"b".repeat(32))).andExpect(status().isNotFound());
    }
    @Test void ownerHttpContractAndRedactedAudit() throws Exception {
        var events = new ArrayList<AgentRuntimeEvent>();
        try (var subscription = bus.subscribe(events::add)) {
            mvc.perform(as("parse",Map.of("diffText",PATCH),alice.id())).andExpect(status().isOk()).andExpect(jsonPath("$.hunks[0].hunkId").value(IDS.getFirst()));
            mvc.perform(as("preview",Map.of("diffText",PATCH,"acceptedHunkIds",List.of(IDS.getFirst())),alice.id()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.patch").value(FIRST)).andExpect(jsonPath("$.effect").value("NO_EFFECT"));
        }
        assertThat(events).hasSize(2); assertThat(events.toString()).doesNotContain("extra", "old", "x#", "context");
    }
    @Test void rejectsDestinationFields() throws Exception {
        mvc.perform(as("parse",Map.of("diffText",FIRST,"workspace","outside"),alice.id())).andExpect(status().isBadRequest());
    }
    @Test void sealedSnapshotSplitsDistantEditsWithoutChangingCandidateOrScore() throws Exception {
        String sessionId = UUID.randomUUID().toString(), turnId = UUID.randomUUID().toString();
        Path owner = dir.resolve(alice.id());
        Path session = java.nio.file.Files.createDirectories(owner.resolve("sessions")).resolve(sessionId + ".json");
        Path sealed = java.nio.file.Files.createDirectories(owner.resolve("runtime").resolve(sessionId).resolve("turns").resolve(turnId)).resolve("candidate-changes.json");
        json.writeValue(session.toFile(), Map.of("id",sessionId,"projectId",project,"turns",List.of(Map.of("id",turnId,
                "status","SUCCEEDED","workPurpose","PROPOSE_PATCH"))));
        json.writeValue(sealed.toFile(), List.of(new CodingService.Change("app.js", "old\na\nb\nc\nlast\n", "new\nextra\na\nb\nc\nend", "modified")));
        var body = Map.of("sessionId",sessionId,"turnId",turnId);
        var response = mvc.perform(as("parse",body,alice.id())).andExpect(status().isOk()).andReturn().getResponse();
        var hunks = json.readTree(response.getContentAsByteArray()).get("hunks");
        assertThat(hunks.size()).isEqualTo(2);
        var selected = new HashMap<String,Object>(body);
        selected.put("acceptedHunkIds",List.of(hunks.get(1).get("hunkId").asText()));
        mvc.perform(as("preview",selected,alice.id())).andExpect(status().isOk()).andExpect(jsonPath("$.conflict").value(false))
                .andExpect(jsonPath("$.patch").value("--- a/app.js\n+++ b/app.js\n@@ -4,2 +4,2 @@\n c\n-last\n+end\n\\ No newline at end of file\n"));
        assertThat(sealed.resolveSibling("verifier-input.json")).doesNotExist();
        try (var user = UserContext.open(alice)) {
            String other = coding.createProject(new CodingService.ProjectInput("other")).id();
            url = url.replace(project,other);
        }
        mvc.perform(as("parse",body,alice.id())).andExpect(status().isNotFound());
    }
    @Test void snapshotInsertDeleteAndMissingFinalNewline() {
        String patch = HunkDiffService.candidateDiff(List.of(new CodingService.Change("a",null,"created\n","added"),
                new CodingService.Change("b","deleted",null,"deleted"),new CodingService.Change("c","a\nb\n","a\nx\nb\n","modified")));
        var hunks = parseUnifiedDiffHunks(patch);
        assertThat(hunks).extracting(HunkDiffService.Hunk::kind).containsExactly("create","delete","modify");
        assertThat(hunks.getLast().lines()).containsExactly(" a","+x"," b");
    }
    @Test void noNewlineMarkerMustActuallyEndTheFile() throws Exception {
        String diff = FIRST + "\\ No newline at end of file\n";
        String id = parseUnifiedDiffHunks(diff).getFirst().hunkId();
        var input = new HunkDiffService.Input(diff,null,null,List.of(id),Map.of("x", "old\nmore\n"),null);
        try (var user = UserContext.open(alice)) {
            assertThat(service.preview(project,input).conflictHunkIds()).containsExactly(id);
        }
        assertThatThrownBy(() -> parseUnifiedDiffHunks(diff+"@@ -2 +2 @@\n-more\n+changed\n")).isInstanceOf(IllegalArgumentException.class);
    }
}
