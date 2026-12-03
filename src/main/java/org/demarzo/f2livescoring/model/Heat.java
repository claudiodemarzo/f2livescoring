package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(
        name = "heat",
        uniqueConstraints = @UniqueConstraint(name = "uq_heat_workout_number", columnNames = {"workout_id", "heat_number"})
)
public class Heat {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "workout_id", nullable = false)
    private Workout workout;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "arena_id", nullable = false)
    private Arena arena;

    @Column(name = "heat_number", nullable = false)
    private int heatNumber;

    @Column(length = 200)
    private String name;

    @Column(name = "scheduled_start_time")
    private LocalDateTime scheduledStartTime;

    @Column(name = "duration_minutes", nullable = false)
    private int durationMinutes = 15;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private HeatStatus status = HeatStatus.SCHEDULED;

    @Column(name = "countdown_seconds", nullable = false)
    private int countdownSeconds = 10;

    @Column(name = "timer_started_at")
    private Instant timerStartedAt;

    @Column(name = "timer_paused_at")
    private Instant timerPausedAt;

    @Column(name = "accumulated_paused_millis", nullable = false)
    private long accumulatedPausedMillis = 0L;

    @Column(name = "timer_stopped_at")
    private Instant timerStoppedAt;

    @OneToMany(mappedBy = "heat", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("laneNumber ASC")
    private List<HeatLane> lanes = new ArrayList<>();

    public void addLane(HeatLane lane) {
        lane.setHeat(this);
        this.lanes.add(lane);
    }

    /**
     * Computes server-authoritative elapsed workout milliseconds (negative during countdown,
     * zero before start, positive while running/paused/finished).
     */
    public long computeElapsedMillis(Instant now) {
        if (timerStartedAt == null) {
            return 0L;
        }
        Instant effectiveEnd;
        if (status == HeatStatus.PAUSED && timerPausedAt != null) {
            effectiveEnd = timerPausedAt;
        } else if ((status == HeatStatus.FINISHED || status == HeatStatus.COMPLETED) && timerStoppedAt != null) {
            effectiveEnd = timerStoppedAt;
        } else {
            effectiveEnd = now;
        }
        long rawMillis = Duration.between(timerStartedAt, effectiveEnd).toMillis() - accumulatedPausedMillis;
        long countdownMillis = countdownSeconds * 1000L;
        return rawMillis - countdownMillis;
    }
}
