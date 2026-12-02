package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "workout_block")
public class WorkoutBlock {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "workout_id", nullable = false)
    private Workout workout;

    @Column(name = "order_index", nullable = false)
    private int orderIndex = 0;

    @Column(length = 150)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "workout_block_type", nullable = false, length = 32)
    private WorkoutBlockType workoutBlockType;

    @Column
    private Integer rounds;

    @Column(name = "time_cap_seconds")
    private Long timeCapSeconds;

    @Column(name = "interval_seconds")
    private Long intervalSeconds;

    @Column(nullable = false)
    private boolean scored = true;

    @Column(name = "score_label", length = 50)
    private String scoreLabel;

    @Enumerated(EnumType.STRING)
    @Column(name = "score_type", length = 32)
    private ScoreType scoreType;

    @Column(name = "target_total_reps")
    private Integer targetTotalReps;

    @Column(name = "tiebreak_enabled", nullable = false)
    private boolean tiebreakEnabled = false;

    @Column(name = "tiebreak_label", length = 150)
    private String tiebreakLabel;

    @Column(name = "points_multiplier", nullable = false, precision = 6, scale = 2)
    private BigDecimal pointsMultiplier = BigDecimal.ONE;

    @OneToMany(mappedBy = "workoutBlock", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("orderIndex ASC")
    private List<WorkoutBlockMovement> movements = new ArrayList<>();

    public void addMovement(WorkoutBlockMovement movement) {
        movement.setWorkoutBlock(this);
        this.movements.add(movement);
    }
}
