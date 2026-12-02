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
    name = "heat_lane",
    uniqueConstraints = @UniqueConstraint(name = "uq_heat_lane_number", columnNames = {"heat_id", "lane_number"})
)
public class HeatLane {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "heat_id", nullable = false)
    private Heat heat;

    @Column(name = "lane_number", nullable = false)
    private int laneNumber;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "participant_id")
    private Participant participant;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "judge_id")
    private Judge judge;

    @Enumerated(EnumType.STRING)
    @Column(name = "live_status", nullable = false, length = 32)
    private LaneLiveStatus liveStatus = LaneLiveStatus.WAITING;

    @Column(name = "current_block_index", nullable = false)
    private int currentBlockIndex = 0;

    @Column(name = "current_round", nullable = false)
    private int currentRound = 1;

    @Column(name = "current_movement_index", nullable = false)
    private int currentMovementIndex = 0;

    @Column(name = "current_reps", nullable = false)
    private int currentReps = 0;

    @Column(name = "no_rep_count", nullable = false)
    private int noRepCount = 0;

    @Column(name = "current_weight", precision = 10, scale = 2)
    private BigDecimal currentWeight;

    @Column(name = "last_tiebreak_seconds", precision = 10, scale = 3)
    private BigDecimal lastTiebreakSeconds;

    @Column(name = "finish_time_seconds", precision = 10, scale = 3)
    private BigDecimal finishTimeSeconds;

    @Column(name = "last_updated_at")
    private Instant lastUpdatedAt;
}
