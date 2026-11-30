package com.yangbin.yangbinaiagent;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
class CitationVerifierTest {
 final CitationVerifier verifier=new CitationVerifier();
 final List<CitationVerifier.EvidenceChunk> evidence=List.of(new CitationVerifier.EvidenceChunk("c1","sandbox.md","沙箱使用 bwrap 隔离文件系统，ERR_BWRAP_04 表示权限不足。"),new CitationVerifier.EvidenceChunk("c2","router.md","SmartRouterService 使用 /api/ai/rag/search 检索知识库。"));
 @Test void validGroundedMixedLanguageCitationsHaveEvidenceSpans(){
  String answer="沙箱使用 bwrap 隔离文件系统[资料1]。SmartRouterService 使用 /api/ai/rag/search 检索知识库[2]。";
  var r=verifier.verify(answer,evidence);assertThat(r.faithfulnessScore()).isEqualTo(1);assertThat(r.citedSentenceCount()).isEqualTo(2);assertThat(r.supportedSentenceCount()).isEqualTo(2);assertThat(r.invalidCitations()).isEmpty();assertThat(r.ungroundedSentences()).isEmpty();assertThat(r.evidenceSpans()).allSatisfy(s->{assertThat(s.supportScore()).isGreaterThanOrEqualTo(.55);assertThat(answer.substring(s.start(),s.end()).trim()).isEqualTo(s.sentence());});
 }
 @Test void citationsAfterChineseAndEnglishPunctuationBelongToTheClaim(){
  String answer="沙箱使用 bwrap 隔离文件系统。[资料1] SmartRouterService 使用 /api/ai/rag/search 检索知识库. [2]";
  var r=verifier.verify(answer,evidence);assertThat(r.citedSentenceCount()).isEqualTo(2);assertThat(r.supportedSentenceCount()).isEqualTo(2);assertThat(r.faithfulnessScore()).isEqualTo(1);
  assertThat(r.evidenceSpans()).allSatisfy(span->assertThat(answer.substring(span.start(),span.end()).trim()).isEqualTo(span.sentence()));
 }
 @Test void invalidIndicesAndUnsupportedClaimsAreRejected(){
  var r=verifier.verify("系统永久免费赠送无限显卡[资料99]。数据库自动备份到月球[1]。",evidence);assertThat(r.invalidCitations()).containsExactly("[资料99]");assertThat(r.ungroundedSentences()).hasSize(2);assertThat(r.faithfulnessScore()).isZero();
 }
 @Test void existingCitationDoesNotSupportUnrelatedEnglishClaim(){
  var r=verifier.verify("Quantum satellites guarantee infinite revenue [2].",evidence);assertThat(r.invalidCitations()).isEmpty();assertThat(r.supportedSentenceCount()).isZero();assertThat(r.ungroundedSentences()).hasSize(1);
 }
 @Test void noCitationAndHugeIndexAreSafe(){
  assertThat(verifier.verify("没有引用的普通陈述。",evidence).citedSentenceCount()).isZero();assertThat(verifier.verify("错误[999999999999999999999]。",evidence).invalidCitations()).hasSize(1);
 }
}
