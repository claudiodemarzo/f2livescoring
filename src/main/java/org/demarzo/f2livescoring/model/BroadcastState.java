package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "broadcast_state")
public class BroadcastState {

    @Id
    private Long id = 1L;

    @Enumerated(EnumType.STRING)
    @Column(name = "active_scene", nullable = false, length = 64)
    private BroadcastScene activeScene = BroadcastScene.IDLE;

    @Column(name = "active_heat_id")
    private Long activeHeatId;

    @Column(name = "active_division_id")
    private Long activeDivisionId;

    @Column(name = "active_slide_id")
    private Long activeSlideId;

    @Column(name = "ticker_text", length = 500)
    private String tickerText;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();
}
