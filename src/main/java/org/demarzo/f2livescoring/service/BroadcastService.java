package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.BroadcastDtos.*;
import org.demarzo.f2livescoring.dto.HeatDtos.HeatResponse;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.DivisionLeaderSummary;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.DivisionLeaderboardResponse;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.LeaderboardRow;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.repository.*;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.Role;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.*;

@Service
@RequiredArgsConstructor
public class BroadcastService {

    private static final long SINGLETON_ID = 1L;

    private final BroadcastStateRepository stateRepository;
    private final BroadcastSlideRepository slideRepository;
    private final EventConfigService eventConfigService;
    private final HeatRepository heatRepository;
    private final DivisionRepository divisionRepository;
    private final HeatService heatService;
    private final LeaderboardService leaderboardService;
    private final ParticipantRepository participantRepository;
    private final JsonHelper jsonHelper;
    private final SimpMessagingTemplate messagingTemplate;

    @Transactional
    public BroadcastState getOrCreateStateEntity() {
        return stateRepository.findById(SINGLETON_ID)
                .orElseGet(() -> {
                    BroadcastState s = new BroadcastState();
                    s.setId(SINGLETON_ID);
                    s.setUpdatedAt(Instant.now());
                    return stateRepository.save(s);
                });
    }

    @Transactional(readOnly = true)
    public BroadcastStateResponse getState() {
        return toStateResponse(stateRepository.findById(SINGLETON_ID).orElseGet(BroadcastState::new));
    }

    @Transactional
    public BroadcastStateResponse updateState(UpdateBroadcastStateRequest req) {
        if (req.activeHeatId() != null && !heatRepository.existsById(req.activeHeatId())) {
            throw new ResourceNotFoundException("Heat not found: " + req.activeHeatId());
        }
        if (req.activeDivisionId() != null && !divisionRepository.existsById(req.activeDivisionId())) {
            throw new ResourceNotFoundException("Division not found: " + req.activeDivisionId());
        }
        if (req.activeSlideId() != null && !slideRepository.existsById(req.activeSlideId())) {
            throw new ResourceNotFoundException("Broadcast slide not found: " + req.activeSlideId());
        }

        BroadcastState state = getOrCreateStateEntity();
        state.setActiveScene(req.activeScene());
        state.setActiveHeatId(req.activeHeatId());
        state.setActiveDivisionId(req.activeDivisionId());
        state.setActiveSlideId(req.activeSlideId());
        state.setTickerText(req.tickerText());
        state.setUpdatedAt(Instant.now());
        BroadcastState saved = stateRepository.saveAndFlush(state);

        BroadcastOverlayPayload payload = buildOverlayPayload(saved);
        sendAfterCommit("/topic/broadcast", payload);
        return toStateResponse(saved);
    }

    private void sendAfterCommit(String destination, Object payload) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    messagingTemplate.convertAndSend(destination, payload);
                }
            });
        } else {
            messagingTemplate.convertAndSend(destination, payload);
        }
    }

    @Transactional(readOnly = true)
    public BroadcastOverlayPayload getOverlayPayload() {
        BroadcastState state = stateRepository.findById(SINGLETON_ID).orElseGet(BroadcastState::new);
        return buildOverlayPayload(state);
    }

    @Transactional(readOnly = true)
    public SpeakerHeatBriefing getSpeakerHeatBriefing(Long heatId) {
        Heat heat = heatService.getDetailedEntity(heatId);
        boolean includeUnpublished = AuthContext.current().atLeast(Role.JUDGE);
        if (!includeUnpublished && !HeatService.isWorkoutReleasedToPublic(heat.getWorkout(), Instant.now())) {
            throw new ResourceNotFoundException("Heat not found: " + heatId);
        }
        HeatResponse heatResponse = heatService.toResponse(heat);
        Long divisionId = heat.getWorkout().getDivision().getId();

        DivisionLeaderboardResponse leaderboard = leaderboardService.getDivisionLeaderboard(divisionId, includeUnpublished);
        boolean hasAnyScores = leaderboard.standings().stream()
                .anyMatch(row -> row.placements().stream()
                        .anyMatch(pl -> pl.scoreId() != null || pl.rank() != null));
        Map<Long, LeaderboardRow> rowByParticipant = new HashMap<>();
        for (LeaderboardRow row : leaderboard.standings()) {
            rowByParticipant.put(row.participantId(), row);
        }

        List<SpeakerLaneCard> cards = new ArrayList<>();
        for (HeatLane lane : heat.getLanes().stream().sorted(Comparator.comparingInt(HeatLane::getLaneNumber)).toList()) {
            if (lane.getParticipant() == null) {
                continue;
            }
            Participant fullParticipant = participantRepository.findByIdWithMembers(lane.getParticipant().getId())
                    .orElse(lane.getParticipant());
            LeaderboardRow lbRow = rowByParticipant.get(fullParticipant.getId());

            List<SpeakerAthleteDetail> athleteDetails = fullParticipant.getMembers().stream()
                    .map(m -> {
                        Athlete a = m.getAthlete();
                        return new SpeakerAthleteDetail(
                                a.getId(),
                                a.getFullName().trim(),
                                a.getBoxClub(),
                                a.getCountry(),
                                a.getBio(),
                                jsonHelper.toStringMap(a.getHighlightsJson()),
                                a.getInstagramHandle(),
                                m.isCaptain()
                        );
                    })
                    .toList();

            cards.add(new SpeakerLaneCard(
                    lane.getLaneNumber(),
                    fullParticipant.getId(),
                    fullParticipant.getDisplayName(),
                    fullParticipant.getBibNumber(),
                    fullParticipant.getBoxClub(),
                    fullParticipant.getCountry(),
                    lbRow != null ? lbRow.overallRank() : null,
                    lbRow != null ? lbRow.totalPoints() : null,
                    hasAnyScores && lbRow != null && lbRow.overallRank() == 1,
                    lane.getJudge() != null ? lane.getJudge().getFullName() : null,
                    lbRow != null ? lbRow.placements() : List.of(),
                    athleteDetails
            ));
        }

        return new SpeakerHeatBriefing(
                heat.getId(),
                heat.getHeatNumber(),
                heat.getName(),
                heat.getArena().getName(),
                heat.getWorkout().getId(),
                heat.getWorkout().getEventNumber(),
                heat.getWorkout().getName(),
                heat.getWorkout().getDescription(),
                divisionId,
                heat.getWorkout().getDivision().getName(),
                heatResponse.timer(),
                cards
        );
    }

    @Transactional(readOnly = true)
    public List<SlideResponse> getAllSlides(boolean activeOnly) {
        List<BroadcastSlide> slides = activeOnly
                ? slideRepository.findAllByActiveTrueOrderByDisplayOrderAscIdAsc()
                : slideRepository.findAllByOrderByDisplayOrderAscIdAsc();
        return slides.stream().map(this::toSlideResponse).toList();
    }

    @Transactional
    public SlideResponse createSlide(SlideRequest req) {
        BroadcastSlide slide = new BroadcastSlide();
        applySlide(slide, req);
        return toSlideResponse(slideRepository.save(slide));
    }

    @Transactional
    public SlideResponse updateSlide(Long id, SlideRequest req) {
        BroadcastSlide slide = slideRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Broadcast slide not found: " + id));
        applySlide(slide, req);
        return toSlideResponse(slideRepository.save(slide));
    }

    @Transactional
    public void deleteSlide(Long id) {
        if (!slideRepository.existsById(id)) {
            throw new ResourceNotFoundException("Broadcast slide not found: " + id);
        }
        slideRepository.deleteById(id);
    }

    private BroadcastOverlayPayload buildOverlayPayload(BroadcastState state) {
        EventConfig config = eventConfigService.getOrCreateEntity();
        BrandingInfo branding = new BrandingInfo(
                config.getName(),
                config.getLocation(),
                config.getBrandPrimaryColor(),
                config.getBrandSecondaryColor(),
                config.getLogoUrl()
        );

        Instant now = Instant.now();
        HeatResponse activeHeat = null;
        if (state.getActiveHeatId() != null) {
            activeHeat = heatRepository.findByIdDetailed(state.getActiveHeatId())
                    .filter(h -> HeatService.isWorkoutReleasedToPublic(h.getWorkout(), now))
                    .map(heatService::toPublicResponse)
                    .orElse(null);
        } else {
            activeHeat = heatRepository
                    .findAllByStatusInOrderByScheduledStartTimeAscHeatNumberAsc(
                            List.of(HeatStatus.RUNNING, HeatStatus.COUNTDOWN, HeatStatus.PAUSED, HeatStatus.WARMUP))
                    .stream()
                    .filter(h -> HeatService.isWorkoutReleasedToPublic(h.getWorkout(), now))
                    .findFirst()
                    .map(h -> heatService.toPublicResponse(heatService.getDetailedEntity(h.getId())))
                    .orElse(null);
        }

        List<HeatResponse> upcomingHeats = heatRepository
                .findAllByStatusInOrderByScheduledStartTimeAscHeatNumberAsc(List.of(HeatStatus.SCHEDULED, HeatStatus.WARMUP))
                .stream()
                .filter(h -> HeatService.isWorkoutReleasedToPublic(h.getWorkout(), now))
                .limit(5)
                .map(h -> heatService.toPublicResponse(heatService.getDetailedEntity(h.getId())))
                .toList();

        List<HeatResponse> finishedHeats = heatRepository
                .findAllByStatusInOrderByScheduledStartTimeAscHeatNumberAsc(List.of(HeatStatus.FINISHED, HeatStatus.COMPLETED))
                .stream()
                .filter(h -> HeatService.isWorkoutReleasedToPublic(h.getWorkout(), now))
                .sorted(Comparator.comparing(Heat::getTimerStoppedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(3)
                .map(h -> heatService.toPublicResponse(heatService.getDetailedEntity(h.getId())))
                .toList();

        List<DivisionLeaderSummary> leaders = leaderboardService.getDivisionLeaders(false);

        DivisionLeaderboardResponse top10 = null;
        Long targetDivId = state.getActiveDivisionId();
        if (targetDivId == null && activeHeat != null) {
            targetDivId = activeHeat.divisionId();
        }
        if (targetDivId == null && !leaders.isEmpty()) {
            targetDivId = leaders.get(0).divisionId();
        }
        if (targetDivId != null) {
            DivisionLeaderboardResponse full = leaderboardService.getDivisionLeaderboard(targetDivId, false);
            List<LeaderboardRow> topRows = full.standings().stream().limit(10).toList();
            top10 = new DivisionLeaderboardResponse(
                    full.divisionId(),
                    full.divisionName(),
                    full.teamSize(),
                    full.scoringSystem(),
                    full.tiebreakStrategy(),
                    full.frozen(),
                    full.frozenAfterEventNumber(),
                    full.generatedAt(),
                    full.columns(),
                    topRows
            );
        }

        List<SlideResponse> activeSlides = getAllSlides(true);
        SlideResponse activeSlide = null;
        if (state.getActiveSlideId() != null) {
            activeSlide = slideRepository.findById(state.getActiveSlideId())
                    .filter(BroadcastSlide::isActive)
                    .map(this::toSlideResponse)
                    .orElse(null);
        }
        if (activeSlide == null && !activeSlides.isEmpty()) {
            activeSlide = activeSlides.get(0);
        }

        return new BroadcastOverlayPayload(
                toStateResponse(state),
                branding,
                activeHeat,
                upcomingHeats,
                finishedHeats,
                top10,
                leaders,
                activeSlide,
                activeSlides
        );
    }

    private void applySlide(BroadcastSlide slide, SlideRequest req) {
        slide.setTitle(req.title().trim());
        slide.setSlideType(req.slideType());
        slide.setSubtitle(req.subtitle());
        slide.setBodyText(req.bodyText());
        slide.setImageUrl(req.imageUrl());
        slide.setBackgroundColor(req.backgroundColor());
        slide.setTextColor(req.textColor());
        slide.setDurationSeconds(req.durationSeconds() != null ? req.durationSeconds() : 10);
        slide.setDisplayOrder(req.displayOrder() != null ? req.displayOrder() : 0);
        slide.setActive(req.active() == null || req.active());
    }

    private BroadcastStateResponse toStateResponse(BroadcastState state) {
        return new BroadcastStateResponse(
                state.getActiveScene(),
                state.getActiveHeatId(),
                state.getActiveDivisionId(),
                state.getActiveSlideId(),
                state.getTickerText(),
                state.getUpdatedAt()
        );
    }

    private SlideResponse toSlideResponse(BroadcastSlide s) {
        return new SlideResponse(
                s.getId(),
                s.getTitle(),
                s.getSlideType(),
                s.getSubtitle(),
                s.getBodyText(),
                s.getImageUrl(),
                s.getBackgroundColor(),
                s.getTextColor(),
                s.getDurationSeconds(),
                s.getDisplayOrder(),
                s.isActive()
        );
    }
}
