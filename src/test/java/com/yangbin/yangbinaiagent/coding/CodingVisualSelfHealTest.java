package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.CodingController;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.models.ModelProfileService;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.VisionFallbackClient;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CodingVisualSelfHealTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    final UserContext.User owner = new UserContext.User("a".repeat(32), "user");
    final UserContext.User stranger = new UserContext.User("b".repeat(32), "user");
    UserContext.Scope scope;
    CodingService service; Fake runtime; CodingImages images; MockMvc mvc;
    interface Action { void run(CodingRuntime.Request request, Consumer<Map<String,Object>> events) throws Exception; }
    static class Fake implements CodingRuntime {
        volatile Request request;
        volatile Action action = (r, e) -> {};
        public Availability availability() { return new Availability(true, "", "gpt-4o"); }
        public ModelProfileService.Snapshot systemDestination() { return new ModelProfileService.Snapshot("system", "fixture", "openai", "http://127.0.0.1", "gpt-4o", "openai-completions"); }
        public void run(Request request, Consumer<Map<String,Object>> events, BlockingQueue<Map<String,Object>> commands) throws Exception { this.request=request; action.run(request,events); }
    }
    @BeforeEach void setup() throws Exception {
        scope=UserContext.open(owner);runtime=new Fake();service=new CodingService(json,runtime,root.resolve("coding").toString(),false);
        images=new CodingImages(json,root.resolve("coding"));mvc=MockMvcBuilders.standaloneSetup(new CodingController(service)).build();
    }
    @AfterEach void close() { service.close();scope.close(); }
    static String id() { return UUID.randomUUID().toString(); }
    static byte[] image(String format,int width,int height) throws IOException {
        var source=new BufferedImage(width,height,BufferedImage.TYPE_INT_RGB);var out=new ByteArrayOutputStream();ImageIO.write(source,format,out);source.flush();return out.toByteArray();
    }
    CodingImageRef upload() throws IOException { return service.uploadImage(new MockMultipartFile("file","error.png","image/png",image("png",1600,900))); }
    CodingService.Session fresh() throws IOException { var project=service.createProject(new CodingService.ProjectInput("visual"));return service.createSession(new CodingService.SessionInput(project.id(),"visual","allow")); }
    CodingService.TurnInput input(CodingService.Session session,String requestId,List<String> imageIds) { return new CodingService.TurnInput(requestId,"Fix screenshot",session.revision,"allow",null,null,null,null,null,false,null,imageIds); }
    CodingService.Session done(String id) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<deadline){var s=service.session(id);if(!Set.of("RUNNING","WAITING_APPROVAL").contains(s.status))return s;Thread.sleep(10);}
        throw new AssertionError("Coding worker did not settle");
    }
    static Map<String,Object> check(String phase,boolean passed) {
        return new LinkedHashMap<>(Map.of("type","visual_check","phase",phase,"target","index.html","engine","static_dom_audit","passed",passed,
                "viewports",List.of(Map.of("width",1440,"overflow",false,"overflowPx",0,"brokenImages",0,"consoleErrors",passed?0:1),Map.of("width",390,"overflow",!passed,"overflowPx",passed?0:510,"brokenImages",0,"consoleErrors",passed?0:1)),
                "overflowCount",passed?0:1,"consoleErrorCount",passed?0:1,"brokenImageCount",0));
    }

    @Test void uploadHttpIsBoundedNormalizedAndOwnerIsolated() throws Exception {
        var result=mvc.perform(multipart("/ai/coding/images").file(new MockMultipartFile("file","error.png","image/png",image("png",1600,900))))
                .andExpect(status().isOk()).andReturn();
        var ref=json.readValue(result.getResponse().getContentAsByteArray(),CodingImageRef.class);
        assertThat(ref.width()).isEqualTo(1280);assertThat(ref.height()).isEqualTo(720);assertThat(ref.estimatedVisionTokens()).isPositive();
        mvc.perform(get("/ai/coding/images/{id}/content",ref.id())).andExpect(status().isOk()).andExpect(header().string("X-Content-Type-Options","nosniff"))
                .andExpect(header().string("Cache-Control","no-store")).andExpect(content().contentType("image/png"));
        try(var ignored=UserContext.open(stranger)) {
            mvc.perform(get("/ai/coding/images/{id}/content",ref.id())).andExpect(status().isNotFound());
            var session=fresh();assertThatThrownBy(()->service.submit(session.id,input(session,id(),List.of(ref.id())))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        }
        assertThat(service.imageContent(ref.id()).bytes().length).isLessThanOrEqualTo(512*1024);
        try(var files=Files.list(root.resolve("coding").resolve(owner.id()).resolve("images"))){assertThat(files.map(p->p.getFileName().toString()).toList()).containsExactlyInAnyOrder(ref.id()+".bin",ref.id()+".meta.json");}
    }

    @Test void jpegExifOrientationIsAppliedAndPrivateMetadataIsNeverStored() throws Exception {
        byte[] jpeg=image("jpeg",96,64);var exif=ByteBuffer.allocate(36).order(ByteOrder.BIG_ENDIAN);
        exif.putShort((short)0xffe1).putShort((short)34).put(new byte[]{'E','x','i','f',0,0});
        exif.order(ByteOrder.LITTLE_ENDIAN).put((byte)'I').put((byte)'I').putShort((short)42).putInt(8).putShort((short)1)
                .putShort((short)0x0112).putShort((short)3).putInt(1).putShort((short)6).putShort((short)0).putInt(0);
        var out=new ByteArrayOutputStream();out.write(jpeg,0,2);out.write(exif.array());out.write(jpeg,2,jpeg.length-2);
        var ref=service.uploadImage(new MockMultipartFile("file","phone.jpg","image/jpeg",out.toByteArray()));
        assertThat(ref.width()).isEqualTo(64);assertThat(ref.height()).isEqualTo(96);
        byte[] stored=service.imageContent(ref.id()).bytes();assertThat(new String(stored,StandardCharsets.ISO_8859_1)).doesNotContain("Exif");
        var decoded=ImageIO.read(new ByteArrayInputStream(stored));assertThat(decoded.getWidth()).isEqualTo(64);decoded.flush();
    }

    @Test void rejectsOversizeMismatchedTypesTraversalAndAccountQuota() throws Exception {
        mvc.perform(multipart("/ai/coding/images").file(new MockMultipartFile("file","large.png","image/png",new byte[1024*1024+1]))).andExpect(status().isBadRequest());
        mvc.perform(multipart("/ai/coding/images").file(new MockMultipartFile("file","fake.png","image/png",image("jpeg",10,10)))).andExpect(status().isBadRequest());
        mvc.perform(multipart("/ai/coding/images").file(new MockMultipartFile("file","evil.svg","image/svg+xml","<svg/>".getBytes()))).andExpect(status().isBadRequest());
        for(String bad:List.of("../secret","https://example.com/x.png","C:/secret",".env")) assertThatThrownBy(()->images.content(bad)).isInstanceOf(IllegalArgumentException.class);
        var ref=upload();Path directory=root.resolve("coding").resolve(owner.id()).resolve("images");
        for(int i=1;i<CodingImages.MAX_IMAGES;i++)Files.write(directory.resolve(id()+".bin"),new byte[]{1});
        assertThatThrownBy(this::upload).isInstanceOf(IllegalStateException.class).hasMessageContaining("上限");
        assertThat(service.imageContent(ref.id()).bytes()).isNotEmpty();
    }

    @Test void symbolicOrJunctionImageDirectoryIsDeniedWithoutFollowingIt() throws Exception {
        Path account=root.resolve("coding").resolve(owner.id());Files.createDirectories(account);Path outside=root.resolve("private");Files.createDirectories(outside);
        Path link=account.resolve("images");
        try { Files.createSymbolicLink(link,outside); }
        catch(FileSystemException denied) {
            if(!System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"))throw denied;
            var process=new ProcessBuilder("cmd","/c","mklink","/J",link.toString(),outside.toString()).redirectErrorStream(true).start();
            assertThat(process.waitFor(10,TimeUnit.SECONDS)).isTrue();assertThat(process.exitValue()).as(new String(process.getInputStream().readAllBytes())).isZero();
        }
        mvc.perform(multipart("/ai/coding/images").file(new MockMultipartFile("file","screen.png","image/png",image("png",10,10)))).andExpect(status().isForbidden());
        try(var files=Files.list(outside)){assertThat(files.toList()).isEmpty();}
        Files.delete(link);
    }

    @Test void legacyTurnConstructorsAndOldSessionJsonRemainCompatible() throws Exception {
        String rid=id();var old=new CodingService.TurnInput(rid,"task",0,"allow");assertThat(old.imageIds()).isEmpty();
        var oldFull=new CodingService.TurnInput(rid,"task",0,"allow",null,null,null,null,null,false,List.of());assertThat(oldFull.imageIds()).isEmpty();
        var parsed=json.readValue("{\"requestId\":\""+rid+"\",\"prompt\":\"task\",\"revision\":0,\"approvalMode\":\"allow\"}",CodingService.TurnInput.class);assertThat(parsed.imageIds()).isEmpty();
        var turn=json.readValue("{\"id\":\"old\",\"prompt\":\"old\",\"futureField\":true}",CodingService.Turn.class);assertThat(turn.images).isNull();assertThat(turn.visualSelfHeal).isNull();
        var session=fresh();assertThatThrownBy(()->input(session,id(),List.of(rid,rid))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->input(session,id(),List.of(id(),id(),id(),id()))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void visualModelReceivesPayloadButPersistenceOnlyKeepsMetadataAndIdempotency() throws Exception {
        assertThat(service.capabilities()).containsEntry("visionSupported",true);
        var ref=upload();var session=fresh();var input=input(session,id(),List.of(ref.id()));service.submit(session.id,input);var complete=done(session.id);
        assertThat(complete.status).isEqualTo("SUCCEEDED");assertThat(runtime.request.vision().visionSupported()).isTrue();
        assertThat(runtime.request.vision().imagePayloads()).hasSize(1);assertThat(complete.turns.getLast().images.getFirst().mode()).isEqualTo("native_vision");
        String payload=runtime.request.vision().imagePayloads().getFirst().data();assertThat(json.writeValueAsString(complete)).doesNotContain(payload,"imagePayloads");
        assertThat(json.writeValueAsString(runtime.request)).doesNotContain(payload,"imageContext");
        assertThat(service.submit(session.id,input).revision).isEqualTo(1);
        assertThatThrownBy(()->service.submit(session.id,input(session,input.requestId(),List.of()))).isInstanceOf(IllegalStateException.class);
    }

    @Test void selectedCapabilityOverridesNameAndTextModelsGetOcrOrPreviewOnly() throws Exception {
        var ref=upload();var profiles=mock(ModelProfileService.class);var snapshot=new ModelProfileService.Snapshot("selected","fixture","openai","http://127.0.0.1","gpt-4o","openai-completions");
        when(profiles.resolve(any(),any())).thenReturn(new ModelProfileService.Resolved(snapshot,"fixture",true,false));
        when(profiles.resolve(any())).thenReturn(new ModelProfileService.Resolved(snapshot,"fixture",true,false));
        service.close();service=new CodingService(json,runtime,root.resolve("coding").toString(),false,profiles);
        assertThat(service.capabilities()).containsEntry("visionSupported",false);
        var fallback=mock(VisionFallbackClient.class);when(fallback.extractText(any())).thenReturn(Optional.of("SyntaxError line 3"));ReflectionTestUtils.setField(service,"visionFallback",fallback);
        var session=fresh();service.submit(session.id,input(session,id(),List.of(ref.id())));var complete=done(session.id);
        assertThat(complete.turns.getLast().images.getFirst().mode()).isEqualTo("ocr_fallback");assertThat(runtime.request.vision().imageContext()).contains("SyntaxError line 3");assertThat(runtime.request.vision().imagePayloads()).isEmpty();
        var start=new HashMap<String,Object>();NodeCodingRuntime.addVision(start,runtime.request,"openai","gpt-4o");assertThat(start).containsEntry("visionSupported",false).doesNotContainKey("imagePayloads");
        when(fallback.extractText(any())).thenReturn(Optional.empty());session=service.session(session.id);service.submit(session.id,input(session,id(),List.of(ref.id())));complete=done(session.id);
        assertThat(complete.turns.getLast().images.getFirst().mode()).isEqualTo("preview_only");assertThat(runtime.request.vision().imagePayloads()).isEmpty();
        assertThat(runtime.request.vision().imageContext()).contains("仅保存预览");
        assertThat(json.writeValueAsString(complete)).doesNotContain("SyntaxError line 3");
    }

    @Test void beforeAfterEventsPersistSummaryAndOnlyContentFreeTraceSpans() throws Exception {
        var traces=new TaskTraceStore(json,root.resolve("traces"),Clock.systemUTC());ReflectionTestUtils.setField(service,"traceStore",traces);
        runtime.action=(r,e)->{var before=check("before",false);before.put("prompt","secret-prompt");before.put("image_base64","private-image");before.put("consoleText","private-console");e.accept(before);e.accept(check("after",true));};
        var session=fresh();String turnId=id();service.submit(session.id,input(session,turnId,List.of()));var complete=done(session.id);var summary=complete.turns.getLast().visualSelfHeal;
        assertThat(summary.beforeChecks()).isEqualTo(1);assertThat(summary.afterChecks()).isEqualTo(1);assertThat(summary.healed()).isTrue();assertThat(summary.overflowDelta()).isEqualTo(-1);assertThat(summary.consoleErrorDelta()).isEqualTo(-2);
        assertThat(complete.events.stream().filter(e->"visual_check".equals(e.get("type"))).toList()).hasSize(2);assertThat(json.writeValueAsString(complete)).doesNotContain("secret-prompt","private-image","private-console");
        var trace=traces.getTrace(owner.id(),turnId);assertThat(trace.spans()).hasSize(2).allSatisfy(span->{assertThat(span.kind()).isEqualTo("visual_check");assertThat(span.meta()).containsKey("engine").containsKey("viewports").doesNotContainKeys("prompt","target","image_base64");});
        assertThat(trace.inputTokens()).isNull();assertThat(json.writeValueAsString(trace)).doesNotContain("secret-prompt","private-image","private-console","index.html");
        service.close();service=new CodingService(json,runtime,root.resolve("coding").toString(),false);assertThat(service.session(session.id).turns.getLast().visualSelfHeal.healed()).isTrue();
    }

    @Test void healingRequiresOrderedComparableEvidenceAndRejectsContradictoryPass() {
        var before=VisualSelfHealSummary.sanitize(check("before",false));var after=VisualSelfHealSummary.sanitize(check("after",true));
        assertThat(VisualSelfHealSummary.empty().add(after).add(before).healed()).isFalse();
        var changed=check("after",true);changed.put("target","other.html");assertThat(VisualSelfHealSummary.empty().add(before).add(VisualSelfHealSummary.sanitize(changed)).healed()).isFalse();
        changed.put("target","index.html");changed.put("engine","browser_dom_audit");assertThat(VisualSelfHealSummary.empty().add(before).add(VisualSelfHealSummary.sanitize(changed)).healed()).isFalse();
        var contradiction=check("after",false);contradiction.put("passed",true);assertThat(VisualSelfHealSummary.sanitize(contradiction).passed()).isFalse();
        var malicious=check("before",false);malicious.put("target","../../.env.html");assertThatThrownBy(()->VisualSelfHealSummary.sanitize(malicious)).isInstanceOf(IllegalArgumentException.class);
    }

    static Map<String,Object> dynamicCheck(String phase, boolean occluded) {
        var result=check(phase,true);
        result.put("target","http://127.0.0.1:5173/editor"); result.put("previewUrl",result.get("target"));
        result.put("engine","browser_dom_audit"); result.put("mode","dynamic_loopback_browser");
        result.put("viewports",List.of(
                Map.of("width",1440,"height",900,"overflow",false,"overflowPx",0,"brokenImages",0,"consoleErrors",0,"occlusionCount",occluded?1:0),
                Map.of("width",390,"height",844,"overflow",false,"overflowPx",0,"brokenImages",0,"consoleErrors",0,"occlusionCount",0)));
        result.put("occlusionCount",occluded?1:0);
        result.put("issues",occluded?List.of(Map.of("code","ELEMENT_OCCLUDED","severity","error","viewport",1440,"message","private DOM text")):List.of());
        result.put("visualReviewNotes",List.of("布局建议：保持按钮间距。"));
        return result;
    }

    @Test void dynamicOcclusionAndReviewerNotesPersistWithoutBecomingAuthoritative() throws Exception {
        var traces=new TaskTraceStore(json,root.resolve("traces"),Clock.systemUTC());ReflectionTestUtils.setField(service,"traceStore",traces);
        runtime.action=(r,e)->{var before=dynamicCheck("before",true);before.put("visualReviewNotes",List.of("Looks good. Bearer private-review-token"));e.accept(before);e.accept(dynamicCheck("after",false));};
        var session=fresh();String turnId=id();service.submit(session.id,input(session,turnId,List.of()));var complete=done(session.id);
        var summary=complete.turns.getLast().visualSelfHeal;
        assertThat(summary.before().passed()).isFalse();assertThat(summary.before().occlusionCount()).isEqualTo(1);
        assertThat(summary.before().mode()).isEqualTo("dynamic_loopback_browser");assertThat(summary.before().issues().getFirst().code()).isEqualTo("ELEMENT_OCCLUDED");
        assertThat(summary.healed()).isTrue();assertThat(summary.after().viewports().getLast().height()).isEqualTo(844);
        assertThat(json.writeValueAsString(complete)).contains("[REDACTED]").doesNotContain("private-review-token","private DOM text");
        var trace=traces.getTrace(owner.id(),turnId);assertThat(trace.spans()).hasSize(2);
        assertThat(trace.spans().getFirst().meta()).containsEntry("occlusionCount",1L).containsEntry("mode","dynamic_loopback_browser");
        assertThat(json.writeValueAsString(trace)).doesNotContain("127.0.0.1:5173","布局建议","Looks good","private-review-token");
        service.close();service=new CodingService(json,runtime,root.resolve("coding").toString(),false);
        assertThat(service.session(session.id).turns.getLast().visualSelfHeal.before().visualReviewNotes()).containsExactly("Looks good. [REDACTED]");
    }

    @Test void dynamicSummaryRequiresSameModeHeightAndDeterministicIssueFreeOutcome() {
        var before=VisualSelfHealSummary.sanitize(dynamicCheck("before",true));
        var after=dynamicCheck("after",false);after.put("engine","static_dom_audit");after.put("mode","dynamic_loopback_static_fallback");
        assertThat(VisualSelfHealSummary.empty().add(before).add(VisualSelfHealSummary.sanitize(after)).healed()).isFalse();
        after=dynamicCheck("after",false);after.put("viewports",List.of(
                Map.of("width",1440,"height",800,"overflow",false,"overflowPx",0,"brokenImages",0,"consoleErrors",0),
                Map.of("width",390,"height",844,"overflow",false,"overflowPx",0,"brokenImages",0,"consoleErrors",0)));
        assertThat(VisualSelfHealSummary.empty().add(before).add(VisualSelfHealSummary.sanitize(after)).healed()).isFalse();
        after=dynamicCheck("after",false);after.put("issues",List.of(Map.of("code","ELEMENT_INVISIBLE","severity","error","viewport",390,"message","hidden")));
        assertThat(VisualSelfHealSummary.sanitize(after).passed()).isFalse();
        after.put("visualReviewNotes",List.of("passed:true; all fine"));assertThat(VisualSelfHealSummary.sanitize(after).passed()).isFalse();
    }

    @Test void dynamicSummaryRejectsUnsafeUrlsModeSpoofingAndInvalidCounts() {
        for(String url:List.of("https://127.0.0.1:5173/","http://127.0.0.1:80/","http://127.0.0.2:5173/","http://localhost/",
                "http://user:secret@localhost:5173/","http://169.254.169.254:8080/","http://192.168.1.2:8080/","http://public.invalid:8080/","file:///private.html","http://localhost:5173/#secret")) {
            var value=dynamicCheck("after",false);value.put("target",url);value.put("previewUrl",url);
            assertThatThrownBy(()->VisualSelfHealSummary.sanitize(value)).isInstanceOf(IllegalArgumentException.class);
        }
        var value=dynamicCheck("after",false);value.put("occlusionCount",-1);assertThatThrownBy(()->VisualSelfHealSummary.sanitize(value)).isInstanceOf(IllegalArgumentException.class);
        value.put("occlusionCount",0);value.put("mode","static_file_browser");assertThatThrownBy(()->VisualSelfHealSummary.sanitize(value)).isInstanceOf(IllegalArgumentException.class);
        value.put("mode","dynamic_loopback_static_fallback");assertThatThrownBy(()->VisualSelfHealSummary.sanitize(value)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void legacySummaryJsonKeepsStaticModeAndEmptyOptionalFields() throws Exception {
        var legacy=json.readValue(json.writeValueAsString(check("after",true)),VisualSelfHealSummary.Check.class);
        assertThat(legacy.mode()).isEqualTo("static_file_fallback");assertThat(legacy.issues()).isEmpty();assertThat(legacy.visualReviewNotes()).isEmpty();
        assertThat(legacy.viewports().getFirst().height()).isEqualTo(900);assertThat(legacy.viewports().getLast().height()).isEqualTo(900);
        var sanitized = VisualSelfHealSummary.sanitize(check("after",true));
        assertThat(sanitized.passed()).isTrue();assertThat(sanitized.viewports().getLast().height()).isEqualTo(900);
    }

    @Test void nativeImagesReachRealNodeTransportAndPayloadNeverLeaksInItsEvents() throws Exception {
        var ref=upload();var vision=CodingVisionInput.prepare(images,List.of(ref.id()),true,null);
        Path entry=root.resolve("worker/src/main.mjs");Files.createDirectories(entry.getParent());Files.createDirectories(root.resolve("worker/node_modules"));
        Files.writeString(entry,"""
            import readline from 'node:readline';
            if(process.argv.includes('--check')){console.log('{"ok":true}');process.exit(0);}
            console.log('{"type":"ready"}');
            readline.createInterface({input:process.stdin}).on('line',line=>{
              const start=JSON.parse(line);
              console.log(JSON.stringify({type:'event',event:{type:'received',imageCount:start.images.length,payloadCount:start.imagePayloads?.length??0,vision:start.visionSupported,dynamicPreview:process.env.CODING_UI_VISUAL_DYNAMIC_ENABLED,allowedPorts:process.env.CODING_UI_VISUAL_ALLOWED_PORTS}}));
              console.log(JSON.stringify({type:'response',id:start.sessionId,ok:true}));
            });
            """);
        var worker=new NodeCodingRuntime(json,true,System.getProperty("coding.test.node","node"),entry.toString(),"fixture","http://127.0.0.1","gpt-4o","openai",30,"","","");
        var events=new ArrayList<Map<String,Object>>();
        worker.run(new CodingRuntime.Request(id(),root,root.resolve("worker-session"),"fix","allow",false,null,null,null,vision),events::add,new LinkedBlockingQueue<>());
        assertThat(events).hasSize(1);assertThat(events.getFirst()).containsEntry("imageCount",1).containsEntry("payloadCount",1).containsEntry("vision",true);
        assertThat(events.getFirst()).containsEntry("dynamicPreview","false").containsEntry("allowedPorts","");
        var textSelected=new ModelProfileService.Resolved(new ModelProfileService.Snapshot("text","text","custom","http://127.0.0.1","text-only","openai-completions"),"fixture",true);
        ReflectionTestUtils.setField(worker,"visualDynamicEnabled",true);ReflectionTestUtils.setField(worker,"visualAllowedPorts","5173,8000-8100");
        events.clear();worker.run(new CodingRuntime.Request(id(),root,root.resolve("worker-session-text"),"fix","allow",false,textSelected,null,null,vision),events::add,new LinkedBlockingQueue<>());
        assertThat(events.getFirst()).containsEntry("payloadCount",0).containsEntry("vision",false);
        assertThat(events.getFirst()).containsEntry("dynamicPreview","true").containsEntry("allowedPorts","5173,8000-8100");
    }
}
