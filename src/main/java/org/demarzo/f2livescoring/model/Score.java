package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(
    name = "score",
    uniqueConstraints = @UniqueConstraint(name = "uq_score_participant_block", columnNames = {"participant_id", "workout_block_id"})
)
public class Score {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "participant_id", nullable = false)
    private Participant participant;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "workout_id", nullable = false)
    private Workout workout;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "workout_block_id", nullable = false)
    private WorkoutBlock workoutBlock;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "heat_lane_id")
    private HeatLane heatLane;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "judge_id")
    private Judge judge;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private ScoreOutcome outcome = ScoreOutcome.COMPLETED;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private ScoreStatus status = ScoreStatus.SUBMITTED;

    @Enumerated(EnumType.STRING)
    @Column(name = "pre_appeal_status", length = 32)
    private ScoreStatus preAppealStatus;

    @Version
    @Column(nullable = false)
    private Long version = 0L;

    @Column(name = "time_seconds", precision = 10, scale = 3)
    private BigDecimal timeSeconds;

    @Column
    private Integer reps;

    @Column(name = "numeric_value", precision = 12, scale = 3)
    private BigDecimal numericValue;

    @Column(name = "tiebreak_seconds", precision = 10, scale = 3)
    private BigDecimal tiebreakSeconds;

    @Column(name = "penalty_reps", nullable = false)
    private int penaltyReps = 0;

    @Column(name = "penalty_seconds", nullable = false, precision = 10, scale = 3)
    private BigDecimal penaltySeconds = BigDecimal.ZERO;

    @Column(name = "no_rep_count", nullable = false)
    private int noRepCount = 0;

    @Column(name = "athlete_confirmed", nullable = false)
    private boolean athleteConfirmed = false;

    @Column(name = "athlete_confirmed_at")
    private Instant athleteConfirmedAt;

    @Column(name = "validated_by", length = 150)
    private String validatedBy;

    @Column(name = "validated_at")
    private Instant validatedAt;

    @Column(columnDefinition = "TEXT")
    private String notes;

    @Column(name = "submitted_at", nullable = false)
    private Instant submittedAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public BigDecimal getEffectiveTimeSeconds() {
        if (timeSeconds == null) {
            return null;
        }
        return timeSeconds.add(penaltySeconds != null ? penaltySeconds : BigDecimal.ZERO);
    }

    public Integer getEffectiveReps() {
        if (reps == null) {
            return null;
        }
        return Math.max(0, reps - penaltyReps);
    }
}
