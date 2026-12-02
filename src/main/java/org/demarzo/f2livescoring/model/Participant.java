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
@Table(name = "participant")
public class Participant {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "division_id", nullable = false)
    private Division division;

    @Column(name = "display_name", nullable = false, length = 200)
    private String displayName;

    @Column(name = "bib_number")
    private Integer bibNumber;

    @Column(name = "box_club", length = 150)
    private String boxClub;

    @Column(length = 80)
    private String country;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private ParticipantStatus status = ParticipantStatus.APPROVED;

    @Column(name = "waiver_accepted", nullable = false)
    private boolean waiverAccepted = false;

    @Column(name = "waiver_accepted_at")
    private Instant waiverAcceptedAt;

    @Column(name = "custom_fields_json", columnDefinition = "TEXT")
    private String customFieldsJson;

    @Column(name = "check_in_code", nullable = false, unique = true, length = 64)
    private String checkInCode;

    @Column(name = "checked_in", nullable = false)
    private boolean checkedIn = false;

    @Column(name = "checked_in_at")
    private Instant checkedInAt;

    @Column(name = "confirmation_pin", nullable = false, length = 16)
    private String confirmationPin;

    @Column(name = "cut_after_event_number")
    private Integer cutAfterEventNumber;

    @Column(name = "registered_at", nullable = false)
    private Instant registeredAt = Instant.now();

    @OneToMany(mappedBy = "participant", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("memberOrder ASC")
    private List<ParticipantMember> members = new ArrayList<>();

    public void addMember(Athlete athlete, boolean captain, int order) {
        ParticipantMember member = new ParticipantMember();
        member.setParticipant(this);
        member.setAthlete(athlete);
        member.setCaptain(captain);
        member.setMemberOrder(order);
        this.members.add(member);
    }
}
