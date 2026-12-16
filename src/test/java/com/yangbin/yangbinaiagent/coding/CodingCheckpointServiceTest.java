package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.CRC32;

import static com.yangbin.yangbinaiagent.coding.CodingCheckpointService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CodingCheckpointServiceTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final AgentEventBus bus = new AgentEventBus();
    private final UserContext.User alice = new UserContext.User("a".repeat(32), "user");
    private final String key = UUID.randomUUID().toString();
    private final Map<String,String> hashes = new HashMap<>(Map.of("src/one.ts", "b".repeat(64)));
    private CodingService coding;
    private CodingCheckpointService service;
    private AccountStorageRegistry registry;
    private String project, url;
    private MockMvc mvc;

    @BeforeEach void setup() throws Exception {
        coding = new CodingService(json, null, dir.resolve("coding").toString(), false);
        try (var ignored = UserContext.open(alice)) { project = createProject(); }
        url = "/api/ai/coding/projects/" + project + "/checkpoints";
        reopen();
        mvc = http(key);
    }
    @AfterEach void close() { coding.close(); }
    private String createProject() throws Exception {
        return coding.createProject(new CodingService.ProjectInput("demo")).id();
    }
    private void reopen() {
        registry = new AccountStorageRegistry(dir, 4096, true);
        service = new CodingCheckpointService(coding, registry, bus);
    }
    private MockMvc http(String token) {
        return MockMvcBuilders.standaloneSetup(new CodingCheckpointController(service, json))
                .addFilters(new InternalApiTokenFilter(token)).build();
    }
    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request) {
        return request.contextPath("/api").header("X-Internal-Token", key).header("X-User-Id", alice.id())
                .header("X-User-Role", "user").contentType("application/json");
    }
    private Save input(String parent) { return new Save("s1", "turn", 7, hashes, "private-note", parent); }
    private Checkpoint root() throws Exception { return service.saveCheckpoint(project, input(null)); }
    private Checkpoint fork(Checkpoint source) throws Exception {
        return service.forkFromCheckpoint(project, source.checkpointId(), new Fork("new-branch", "private-reason"));
    }
    @Test void allRoutesRequireLoginEvenWithLocalDefaults() throws Exception {
        for (var client : List.of(mvc, http(""))) {
            client.perform(post(url).contextPath("/api").contentType("application/json")).andExpect(status().isUnauthorized());
            client.perform(post(url+"/id/fork").contextPath("/api").contentType("application/json")).andExpect(status().isUnauthorized());
            client.perform(get(url+"/id/lineage").contextPath("/api")).andExpect(status().isUnauthorized());
        }
        assertEquals(401, assertThrows(ResponseStatusException.class, this::root).getStatusCode().value());
    }
    @Test void authenticatedHttpRoundTrip() throws Exception {
        String result = mvc.perform(auth(post(url)).content(json.writeValueAsBytes(input(null))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var root = json.readValue(result, Checkpoint.class);
        String branch = mvc.perform(auth(post(url+"/"+root.checkpointId()+"/fork")).content("{\"newSessionId\":\"b\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var id = json.readValue(branch, Checkpoint.class).checkpointId();
        mvc.perform(auth(get(url+"/"+id+"/lineage"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.integrityVerified").value(true))
                .andExpect(jsonPath("$.lineage[0].sha256").value(root.sha256()))
                .andExpect(jsonPath("$.lineage[1].sessionId").value("b"));
    }
    @Test void rejectsForeignProject() throws Exception {
        try (var ignored = UserContext.open(new UserContext.User("b".repeat(32), "user"))) {
            assertEquals(404, assertThrows(ResponseStatusException.class, this::root).getStatusCode().value());
        }
    }
    @Test void sameOwnerCannotCrossProject() throws Exception {
        try (var ignored = UserContext.open(alice)) {
            var id = root().checkpointId();
            var other = createProject();
            assertThrows(ResponseStatusException.class, () -> service.saveCheckpoint(other, input(id)));
            assertThrows(ResponseStatusException.class, () -> service.forkFromCheckpoint(other,id,new Fork("x",null)));
            assertThrows(ResponseStatusException.class, () -> service.listLineage(other,id));
            assertEquals(0,bus.stats().publishedCount());
        }
    }
    @Test void missingAndInvalidIdsAreNotRoots() {
        try (var ignored = UserContext.open(alice)) {
            assertThrows(ResponseStatusException.class, () -> service.saveCheckpoint(project,input(UUID.randomUUID().toString())));
            assertThrows(IllegalArgumentException.class, () -> service.listLineage(project,"../other"));
            assertThrows(IllegalArgumentException.class, () -> service.forkFromCheckpoint(project,null,new Fork("x",null)));
        }
    }
    @Test void forkLeavesOriginalAndCopiesImmutableState() throws Exception {
        try (var ignored = UserContext.open(alice)) {
            var root = root();
            hashes.clear();
            var child = fork(root);
            assertEquals(1, child.workspaceHashes().size());
            assertThrows(UnsupportedOperationException.class, () -> child.workspaceHashes().clear());
            assertEquals(root.workspaceHashes(),child.workspaceHashes());
            assertEquals(root.checkpointId(),child.parentCheckpointId());
            assertNotEquals(child.sha256(),root.sha256());
            assertTrue(root.sha256().matches("[a-f0-9]{64}"));
            assertEquals(List.of(root),service.listLineage(project,root.checkpointId()).lineage());
        }
    }
    @Test void forkPublishesOnlySafeMetrics() throws Exception {
        try (var ignored = UserContext.open(alice)) {
            fork(root());
            var events = bus.recent(alice.id(),10);
            assertEquals(1,events.size());
            var event = events.getFirst();
            assertEquals(AgentRuntimeEvent.EventType.CHECKPOINT_FORKED,event.eventType());
            assertEquals(Map.of("count",1L),event.metrics());
            for (String secret : List.of("private-", "one.ts", "new-branch", project)) assertFalse(event.toString().contains(secret));
        }
    }
    @Test void rejectsAncestorSessionReuse() throws Exception {
        try (var ignored = UserContext.open(alice)) {
            var child = fork(root());
            assertThrows(IllegalArgumentException.class, () -> service.forkFromCheckpoint(project,child.checkpointId(),new Fork("s1","")));
            assertEquals(1,bus.stats().publishedCount());
        }
    }
    @Test void replayAndCompactionPreserveFullOrder() throws Exception {
        try (var ignored = UserContext.open(alice)) {
            var root = root();
            var step = service.saveCheckpoint(project,input(root.checkpointId()));
            var tip = fork(step);
            registry.compact(alice.id(),"coding-checkpoints");
            reopen();
            assertEquals(new Lineage(List.of(root,step,tip),true),service.listLineage(project,tip.checkpointId()));
        }
    }
    @Test void changedPayloadWithValidFrameChecksumIsRejectedOnReplay() throws Exception {
        try (var ignored = UserContext.open(alice)) {
            var root = root();
            Path folder = dir.resolve(alice.id()).resolve("wal/coding-checkpoints");
            Path wal;
            try (var files = Files.list(folder)) { wal = files.filter(p->p.toString().endsWith(".wal")).findFirst().orElseThrow(); }
            String frame = Files.readString(wal).replace("private-note","changed-note");
            String body = frame.substring(24).stripTrailing();
            CRC32 crc = new CRC32();
            crc.update(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Files.writeString(wal, frame.substring(0,15)+"%08x".formatted(crc.getValue())+frame.substring(23));
            reopen();
            assertThrows(ResponseStatusException.class, () -> fork(root));
            assertEquals(1,registry.health(alice.id()).corruptFramesSkipped());
            assertTrue(bus.recent(alice.id(),1).isEmpty());
        }
    }
    @Test void boundsDepthWithoutLosingRoot() throws Exception {
        try (var ignored = UserContext.open(alice)) {
            var first = root();
            var last = first;
            for (int i=1;i<MAX_DEPTH;i++) last = service.saveCheckpoint(project,input(last.checkpointId()));
            var tip = last;
            assertThrows(IllegalStateException.class, () -> fork(tip));
            var chain = service.listLineage(project,tip.checkpointId()).lineage();
            assertEquals(MAX_DEPTH,chain.size());
            assertEquals(first,chain.getFirst());
        }
    }
    @Test void refusesUnsafeOrMalformedWorkspaceMetadata() {
        try (var ignored = UserContext.open(alice)) {
            for (String name : List.of("../x", "a/.env", "C:/x", "bad\\path", "a//b", "/x")) {
                hashes.put(name,"c".repeat(64));
                assertThrows(IllegalArgumentException.class, this::root);
                hashes.remove(name);
            }
            hashes.put("ok","short");
            assertThrows(IllegalArgumentException.class,this::root);
        }
    }
    @Test void rejectsUnknownFieldsDuplicatesAndLargeBodies() throws Exception {
        for (String body : List.of("{\"ownerId\":\"admin\"}","{\"stepIndex\":1,\"stepIndex\":2}","{} {}"))
            mvc.perform(auth(post(url)).content(body)).andExpect(status().isBadRequest());
        mvc.perform(auth(post(url)).content("x".repeat(131073))).andExpect(status().isPayloadTooLarge());
    }
}
