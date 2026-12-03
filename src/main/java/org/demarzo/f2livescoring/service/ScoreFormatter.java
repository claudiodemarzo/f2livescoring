package org.demarzo.f2livescoring.service;

import org.demarzo.f2livescoring.model.Score;
import org.demarzo.f2livescoring.model.ScoreOutcome;
import org.demarzo.f2livescoring.model.ScoreType;
import org.demarzo.f2livescoring.model.WorkoutBlock;

import java.math.BigDecimal;
import java.math.RoundingMode;

public final class ScoreFormatter {

    private ScoreFormatter() {
    }

    public static String format(Score score, WorkoutBlock block) {
        if (score == null) {
            return "-";
        }
        ScoreOutcome outcome = score.getOutcome();
        if (outcome == ScoreOutcome.DNS || outcome == ScoreOutcome.DNF || outcome == ScoreOutcome.WD || outcome == ScoreOutcome.DQ) {
            return outcome.name();
        }
        ScoreType scoreType = block != null && block.getScoreType() != null ? block.getScoreType() : ScoreType.REPS;

        if (scoreType == ScoreType.TIME) {
            if (outcome == ScoreOutcome.CAPPED) {
                Integer effectiveReps = score.getEffectiveReps();
                if (block != null && block.getTargetTotalReps() != null && effectiveReps != null) {
                    int remaining = Math.max(0, block.getTargetTotalReps() - effectiveReps);
                    return "CAP + " + remaining + " (" + effectiveReps + " reps)";
                }
                return "CAP (" + (effectiveReps != null ? effectiveReps : 0) + " reps)";
            }
            return formatTime(score.getEffectiveTimeSeconds());
        }

        if (scoreType == ScoreType.REPS) {
            Integer reps = score.getEffectiveReps();
            return (reps != null ? reps : 0) + " reps";
        }

        BigDecimal val = score.getNumericValue();
        if (val == null && score.getEffectiveReps() != null) {
            val = BigDecimal.valueOf(score.getEffectiveReps());
        }
        String num = val != null ? val.stripTrailingZeros().toPlainString() : "0";
        return switch (scoreType) {
            case WEIGHT -> num + " kg";
            case DISTANCE -> num + " m";
            case CALORIES -> num + " cal";
            case WATTS -> num + " W";
            case POINTS -> num + " pts";
            default -> num;
        };
    }

    public static String formatTime(BigDecimal seconds) {
        if (seconds == null) {
            return "-";
        }
        BigDecimal rounded = seconds.max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        long wholeSeconds = rounded.longValue();
        long mins = wholeSeconds / 60;
        long secs = wholeSeconds % 60;
        BigDecimal frac = rounded.remainder(BigDecimal.ONE);
        if (frac.compareTo(BigDecimal.ZERO) > 0) {
            String fracStr = frac.stripTrailingZeros().toPlainString().substring(1); // ".5" or ".25"
            return String.format("%02d:%02d%s", mins, secs, fracStr);
        }
        return String.format("%02d:%02d", mins, secs);
    }
}
