package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "workout")
public class Workout {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(name = "event_number", nullable = false)
    private Integer eventNumber;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "division_id", nullable = false)
    private Division division;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(name = "movement_standards", columnDefinition = "TEXT")
    private String movementStandards;

    @Column(name = "flow_notes", columnDefinition = "TEXT")
    private String flowNotes;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private WorkoutStatus status = WorkoutStatus.DRAFT;

    @Column(name = "release_at")
    private Instant releaseAt;

    @Column(name = "scores_revealed", nullable = false)
    private boolean scoresRevealed = true;

    @Column(name = "is_final", nullable = false)
    private boolean isFinal = false;

    @Column(name = "cut_top_n")
    private Integer cutTopN;

    @Column(name = "default_duration_minutes")
    private Integer defaultDurationMinutes;

    @OneToMany(mappedBy = "workout", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("orderIndex ASC")
    private List<WorkoutBlock> blocks = new ArrayList<>();

    public void addBlock(WorkoutBlock block) {
        block.setWorkout(this);
        this.blocks.add(block);
    }

    public int estimateDurationMinutes() {
        if (defaultDurationMinutes != null && defaultDurationMinutes > 0) {
            return defaultDurationMinutes;
        }
        long totalSeconds = blocks.stream()
                .mapToLong(b -> b.getTimeCapSeconds() != null ? b.getTimeCapSeconds() : 0L)
                .sum();
        if (totalSeconds <= 0) {
            return 15;
        }
        return (int) Math.max(1, Math.ceil(totalSeconds / 60.0));
    }
}
