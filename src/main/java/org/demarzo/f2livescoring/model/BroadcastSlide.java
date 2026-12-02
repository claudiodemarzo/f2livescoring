package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "broadcast_slide")
public class BroadcastSlide {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 200)
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(name = "slide_type", nullable = false, length = 32)
    private SlideType slideType = SlideType.SPONSOR;

    @Column(length = 255)
    private String subtitle;

    @Column(name = "body_text", columnDefinition = "TEXT")
    private String bodyText;

    @Column(name = "image_url", length = 500)
    private String imageUrl;

    @Column(name = "background_color", length = 32)
    private String backgroundColor;

    @Column(name = "text_color", length = 32)
    private String textColor;

    @Column(name = "duration_seconds", nullable = false)
    private int durationSeconds = 10;

    @Column(name = "display_order", nullable = false)
    private int displayOrder = 0;

    @Column(nullable = false)
    private boolean active = true;
}
