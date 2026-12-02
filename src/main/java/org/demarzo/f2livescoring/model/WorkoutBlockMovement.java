package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "workout_block_movement")
public class WorkoutBlockMovement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "workout_block_id", nullable = false)
    private WorkoutBlock workoutBlock;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "movement_id", nullable = false)
    private Movement movement;

    @Column(name = "order_index", nullable = false)
    private int orderIndex = 0;

    @Column
    private Integer reps;

    @Column(precision = 10, scale = 2)
    private BigDecimal volume;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private Unit unit = Unit.NONE;

    @Column(length = 255)
    private String notes;
}
