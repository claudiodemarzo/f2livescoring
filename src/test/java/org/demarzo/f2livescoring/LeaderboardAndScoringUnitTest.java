package org.demarzo.f2livescoring;

import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.service.HeatService;
import org.demarzo.f2livescoring.service.LeaderboardService;
import org.demarzo.f2livescoring.service.ScoreFormatter;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LeaderboardAndScoringUnitTest {

    private final LeaderboardService leaderboardService =
            new LeaderboardService(null, null, null, null, null, null);

    @Test
    void centerLaneSeedingFollowsCrossFitAndCircle21Order() {
        assertThat(HeatService.computeCenterLaneOrder(6)).containsExactly(3, 4, 2, 5, 1, 6);
        assertThat(HeatService.computeCenterLaneOrder(5)).containsExactly(3, 4, 2, 5, 1);
        assertThat(HeatService.computeCenterLaneOrder(8)).containsExactly(4, 5, 3, 6, 2, 7, 1, 8);
    }

    @Test
    void serverTimerComputesCountdownRunningPausedAndStoppedWithoutDrift() {
        Heat heat = new Heat();
        heat.setCountdownSeconds(10);
        Instant t0 = Instant.parse("2026-12-01T10:00:00Z");
        heat.setTimerStartedAt(t0);
        heat.setStatus(HeatStatus.COUNTDOWN);

        // 3s after start -> -7000ms (still in 10s countdown)
        assertThat(heat.computeElapsedMillis(t0.plusSeconds(3))).isEqualTo(-7000L);

        // 25s after start -> +15000ms workout time
        heat.setStatus(HeatStatus.RUNNING);
        assertThat(heat.computeElapsedMillis(t0.plusSeconds(25))).isEqualTo(15000L);

        // Paused at +25s; checking 100s later should still report 15000ms
        heat.setStatus(HeatStatus.PAUSED);
        heat.setTimerPausedAt(t0.plusSeconds(25));
        assertThat(heat.computeElapsedMillis(t0.plusSeconds(125))).isEqualTo(15000L);

        // Resumed after 30s pause -> accumulatedPausedMillis = 30000
        heat.setAccumulatedPausedMillis(30_000L);
        heat.setTimerPausedAt(null);
        heat.setStatus(HeatStatus.RUNNING);
        // At t0 + 65s: 65s - 30s pause - 10s countdown = 25000ms
        assertThat(heat.computeElapsedMillis(t0.plusSeconds(65))).isEqualTo(25_000L);

        // Stopped at t0 + 70s -> frozen at 30000ms
        heat.setStatus(HeatStatus.FINISHED);
        heat.setTimerStoppedAt(t0.plusSeconds(70));
        assertThat(heat.computeElapsedMillis(t0.plusSeconds(300))).isEqualTo(30_000L);
    }

    @Test
    void forTimeScoreComparisonHandlesCompletedCappedPenaltiesTiebreakAndDns() {
        WorkoutBlock block = new WorkoutBlock();
        block.setScoreType(ScoreType.TIME);
        block.setTargetTotalReps(135);

        Score fast = score(ScoreOutcome.COMPLETED, new BigDecimal("310"), null, null, null);
        Score slow = score(ScoreOutcome.COMPLETED, new BigDecimal("350"), null, null, null);
        Score fastWithPenalty = score(ScoreOutcome.COMPLETED, new BigDecimal("310"), null, null, null);
        fastWithPenalty.setPenaltySeconds(new BigDecimal("60")); // effective 370s -> worse than 350s

        Score capHighReps = score(ScoreOutcome.CAPPED, null, 120, null, new BigDecimal("420"));
        Score capTieRepsFasterTb = score(ScoreOutcome.CAPPED, null, 120, null, new BigDecimal("395"));
        Score capLowReps = score(ScoreOutcome.CAPPED, null, 95, null, new BigDecimal("300"));
        Score dns = score(ScoreOutcome.DNS, null, null, null, null);

        List<Score> ordered = new java.util.ArrayList<>(List.of(
                dns, capLowReps, fastWithPenalty, capHighReps, slow, capTieRepsFasterTb, fast
        ));
        ordered.sort((a, b) -> leaderboardService.compareScores(a, b, block));

        assertThat(ordered).containsExactly(
                fast,
                slow,
                fastWithPenalty,
                capTieRepsFasterTb,
                capHighReps,
                capLowReps,
                dns
        );

        assertThat(ScoreFormatter.format(fast, block)).isEqualTo("05:10");
        assertThat(ScoreFormatter.format(capHighReps, block)).isEqualTo("CAP + 15 (120 reps)");
        assertThat(ScoreFormatter.format(dns, block)).isEqualTo("DNS");
    }

    @Test
    void weightAndAmrapScoreComparisonUsesHigherValueThenLowerTiebreak() {
        WorkoutBlock weightBlock = new WorkoutBlock();
        weightBlock.setScoreType(ScoreType.WEIGHT);

        Score lift120Late = score(ScoreOutcome.COMPLETED, null, null, new BigDecimal("120.5"), new BigDecimal("200"));
        Score lift120Early = score(ScoreOutcome.COMPLETED, null, null, new BigDecimal("120.5"), new BigDecimal("150"));
        Score lift115 = score(ScoreOutcome.COMPLETED, null, null, new BigDecimal("115"), new BigDecimal("90"));

        assertThat(leaderboardService.compareScores(lift120Early, lift120Late, weightBlock)).isNegative();
        assertThat(leaderboardService.compareScores(lift120Late, lift115, weightBlock)).isNegative();
        assertThat(ScoreFormatter.format(lift120Early, weightBlock)).isEqualTo("120.5 kg");
    }

    private Score score(ScoreOutcome outcome, BigDecimal time, Integer reps, BigDecimal numeric, BigDecimal tb) {
        Score s = new Score();
        s.setOutcome(outcome);
        s.setTimeSeconds(time);
        s.setReps(reps);
        s.setNumericValue(numeric);
        s.setTiebreakSeconds(tb);
        return s;
    }
}
