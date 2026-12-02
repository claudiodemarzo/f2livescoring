package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDate;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "athlete")
public class Athlete {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 120)
    private String name;

    @Column(nullable = false, length = 120)
    private String surname;

    @Column(length = 200)
    private String email;

    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private Gender gender;

    @Column(name = "date_of_birth")
    private LocalDate dateOfBirth;

    @Column(name = "box_club", length = 150)
    private String boxClub;

    @Column(length = 80)
    private String country;

    @Column(columnDefinition = "TEXT")
    private String bio;

    @Column(name = "highlights_json", columnDefinition = "TEXT")
    private String highlightsJson;

    @Column(name = "instagram_handle", length = 120)
    private String instagramHandle;

    public String getFullName() {
        return (name != null ? name : "") + " " + (surname != null ? surname : "");
    }
}
