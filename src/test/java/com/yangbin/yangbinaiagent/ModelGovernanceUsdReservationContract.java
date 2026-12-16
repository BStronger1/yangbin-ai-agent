package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

/** Inherited by PiiOutboundAndUsdReservationTest so the required gate suite covers both guards. */
abstract class ModelGovernanceUsdReservationContract {
    @TempDir Path usdDir;
    private final UserContext.User usdOwner=new UserContext.User("c".repeat(32),"user");
    private final UserContext.User usdOther=new UserContext.User("d".repeat(32),"user");
    private final Clock usdClock=Clock.fixed(Instant.parse("2026-12-04T12:00:00Z"),ZoneOffset.UTC);
    private ModelGovernance usdGovernance() {
        return new ModelGovernance(new ObjectMapper(),usdDir,usdClock,
                new ModelGovernance.Limits(32,64,1000,100_000_000,128));
    }
    private ModelGovernance.Lease usdReserve(ModelGovernance governance) {
        return UserContext.call(usdOwner,()->governance.reserve("deepseek","deepseek-v4.1-flash-1017",100_000));
    }

    @Test void conservativeUsdUsesFrozenOutputPriceAndDoesNotInventUnknownPrices() {
        assertThat(ModelGovernance.estimateConservativeReservationUsd("deepseek-v4-pro",1_000_000)).isEqualTo(3.96);
        assertThat(ModelGovernance.estimateConservativeReservationUsd("DEEPSEEK-V4.1-FLASH-1017",100_000)).isEqualTo(0.12);
        assertThat(ModelGovernance.estimateConservativeReservationUsd("Qwen/Qwen3-4B",100_000)).isZero();
        assertThat(ModelGovernance.estimateConservativeReservationUsd("future-model",100_000)).isZero();
        assertThat(ModelGovernance.estimateConservativeReservationUsd(null,100_000)).isZero();
        assertThat(ModelGovernance.estimateConservativeReservationUsd("deepseek-v4-pro",0)).isZero();
    }

    @Test void concurrentUsdAdmissionCannotPierceCapAndSettlementAllowsAnotherRequest() throws Exception {
        var governance=usdGovernance();governance.setDailyUsdCap(0.50);
        var start=new CountDownLatch(1);var accepted=new CopyOnWriteArrayList<ModelGovernance.Lease>();
        var denied=new AtomicInteger();var peak=new java.util.concurrent.atomic.AtomicReference<>(0.0);
        try(var pool=Executors.newFixedThreadPool(24)) {
            var jobs=new ArrayList<Future<?>>();
            for(int i=0;i<24;i++)jobs.add(pool.submit(()->{
                try {
                    start.await();
                    try(var scope=UserContext.open(usdOwner)) {
                        try {accepted.add(governance.reserve("deepseek","deepseek-v4.1-flash-1017",100_000));}
                        catch(ModelGovernance.Denied expected) {
                            assertThat(expected).hasMessage("今日估算及在途预扣费用将超出上限，已触发成本熔断");denied.incrementAndGet();
                        }
                        double total=governance.inFlightUsdReserved()+governance.estimatedUsdSpent();
                        peak.accumulateAndGet(total,Math::max);assertThat(total).isLessThanOrEqualTo(0.50);
                    }
                } catch(InterruptedException interrupted) {Thread.currentThread().interrupt();throw new AssertionError(interrupted);}
            }));
            start.countDown();for(var job:jobs)job.get(20,TimeUnit.SECONDS);
        }
        assertThat(accepted).hasSize(4);assertThat(denied).hasValue(20);assertThat(peak.get()).isEqualTo(0.48);
        try(var scope=UserContext.open(usdOwner)) {
            assertThat(governance.summary().active()).isEqualTo(4);
            governance.finish(accepted.getFirst(),10_000L,0L,"SUCCEEDED");
            assertThat(governance.inFlightUsdReserved()).isCloseTo(0.36,within(1e-12));
            assertThat(governance.estimatedUsdSpent()).isEqualTo(0.003);
            var next=usdReserve(governance);assertThat(governance.inFlightUsdReserved()).isEqualTo(0.48);
            assertThatThrownBy(()->usdReserve(governance)).isInstanceOf(ModelGovernance.Denied.class);
            for(var lease:accepted)governance.finish(lease,0L,0L,"SUCCEEDED");
            governance.finish(next,0L,0L,"SUCCEEDED");
            assertThat(governance.inFlightUsdReserved()).isZero();assertThat(governance.summary().active()).isZero();
            System.out.println("USD_RESERVATION concurrent=24 accepted=4 denied=20 peakUsd=0.48 capUsd=0.50 released=true");
        }
    }

    @Test void usdIsOwnerScopedAndDisabledCapStillTracksReservations() {
        var governance=usdGovernance();var first=usdReserve(governance);var second=usdReserve(governance);
        assertThat(UserContext.call(usdOwner,governance::inFlightUsdReserved)).isEqualTo(0.24);
        assertThat(UserContext.call(usdOther,governance::inFlightUsdReserved)).isZero();
        governance.setDailyUsdCap(0.12);
        assertThatThrownBy(()->usdReserve(governance)).isInstanceOf(ModelGovernance.Denied.class);
        var other=UserContext.call(usdOther,()->governance.reserve("deepseek","deepseek-v4.1-flash",100_000));
        assertThat(UserContext.call(usdOther,governance::inFlightUsdReserved)).isEqualTo(0.12);
        governance.finish(first,null,null,"CANCELLED");governance.finish(second,null,null,"CANCELLED");
        governance.finish(other,0L,0L,"SUCCEEDED");
        assertThat(UserContext.call(usdOwner,governance::inFlightUsdReserved)).isZero();
    }

    @Test void usdReserveDiskFailureRollsBackLedgerAndAllInFlightState() throws Exception {
        var governance=usdGovernance();governance.setDailyUsdCap(0.12);
        var lease=usdReserve(governance);governance.finish(lease,0L,0L,"SUCCEEDED");
        Path ledger=usdDir.resolve(usdOwner.id()).resolve("2026-12-04.json");
        Path saved=ledger.resolveSibling("saved.json");Files.move(ledger,saved);Files.createDirectory(ledger);
        Files.writeString(ledger.resolve("not-empty"),"fixture");
        assertThatThrownBy(()->usdReserve(governance)).isInstanceOf(IllegalStateException.class).hasMessageContaining("账本");
        assertThat(UserContext.call(usdOwner,governance::inFlightUsdReserved)).isZero();
        assertThat(UserContext.call(usdOwner,governance::summary).active()).isZero();
        assertThat(UserContext.call(usdOwner,governance::summary).requests()).isEqualTo(1);
        Files.delete(ledger.resolve("not-empty"));Files.delete(ledger);Files.move(saved,ledger);
        assertThat(usdReserve(governance)).isNotNull();
    }

    @Test void failedUsdSettlementKeepsReservationUntilDurableRecovery() throws Exception {
        var governance=usdGovernance();governance.setDailyUsdCap(0.13);var lease=usdReserve(governance);
        Path owner=usdDir.resolve(usdOwner.id()),saved=usdDir.resolve("saved-owner");
        Files.move(owner,saved);Files.writeString(owner,"fixture");
        assertThatThrownBy(()->governance.finish(lease,10_000L,0L,"SUCCEEDED")).isInstanceOf(IllegalStateException.class);
        assertThat(UserContext.call(usdOwner,governance::inFlightUsdReserved)).isEqualTo(0.12);
        assertThatThrownBy(()->usdReserve(governance)).isInstanceOf(IllegalStateException.class);
        Files.delete(owner);Files.move(saved,owner);
        var next=usdReserve(governance); // flushes pending settlement before testing the USD limit
        assertThat(UserContext.call(usdOwner,governance::estimatedUsdSpent)).isEqualTo(0.003);
        assertThat(UserContext.call(usdOwner,governance::inFlightUsdReserved)).isEqualTo(0.12);
        governance.finish(lease,999L,999L,"FAILED");
        governance.finish(next,0L,0L,"SUCCEEDED");
        assertThat(UserContext.call(usdOwner,governance::inFlightUsdReserved)).isZero();
    }

    @Test void forgedLeaseCannotReleaseAnotherOwnersUsdAndDuplicateFinishIsIdempotent() {
        var governance=usdGovernance();var lease=usdReserve(governance);
        assertThatThrownBy(()->governance.finish(new ModelGovernance.Lease(lease.traceId(),usdOther.id(),lease.day()),0L,0L,"SUCCEEDED"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(UserContext.call(usdOwner,governance::inFlightUsdReserved)).isEqualTo(0.12);
        governance.finish(lease,10L,20L,"SUCCEEDED");governance.finish(lease,1000L,2000L,"SUCCEEDED");
        assertThat(UserContext.call(usdOwner,governance::inFlightUsdReserved)).isZero();
        assertThat(UserContext.call(usdOwner,governance::summary).knownTokens()).isEqualTo(30);
    }

    @Test void usdDenialHappensBeforeCallingDelegateAndKeepsLegacyJsonShape() throws Exception {
        var governance=usdGovernance();governance.setDailyUsdCap(0.000001);var calls=new AtomicInteger();
        var model=governance.govern(p->{calls.incrementAndGet();return null;},"deepseek","deepseek-v4.1-flash");
        try(var scope=UserContext.open(usdOwner)) {
            assertThatThrownBy(()->model.call(new org.springframework.ai.chat.prompt.Prompt("fixture"))).isInstanceOf(ModelGovernance.Denied.class);
            assertThat(calls).hasValue(0);assertThat(governance.events()).isEmpty();
            assertThat(governance.inFlightUsdReserved()).isZero();
            var fields=new HashSet<String>();new ObjectMapper().valueToTree(governance.summary()).fieldNames().forEachRemaining(fields::add);
            assertThat(fields).containsExactlyInAnyOrder("day","timezone","limits","active","globalActive","requests","knownTokens",
                    "unknownUsageRequests","budgetChargedTokens","remainingTokens","failures","costStatus","scope","latency");
        }
    }
}
