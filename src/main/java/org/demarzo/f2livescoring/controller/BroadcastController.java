package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.BroadcastDtos.*;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.BroadcastService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@Tag(name = "Broadcast / Live-Drop & Speaker", description = "OBS/TV overlay scene controller, sponsor slides, live overlay feed, and Host/Speaker commentary cards")
public class BroadcastController {

    private final BroadcastService broadcastService;

    @GetMapping("/broadcast/state")
    @Operation(summary = "Get current broadcast overlay scene state")
    public ResponseEntity<BroadcastStateResponse> getState() {
        return ResponseEntity.ok(broadcastService.getState());
    }

    @PutMapping("/broadcast/state")
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Switch active broadcast scene/heat/division/slide/ticker and push to /topic/broadcast")
    public ResponseEntity<BroadcastStateResponse> updateState(@Valid @RequestBody UpdateBroadcastStateRequest request) {
        return ResponseEntity.ok(broadcastService.updateState(request));
    }

    @GetMapping("/broadcast/overlay")
    @Operation(summary = "Get full aggregated OBS/TV live overlay payload (branding, active/upcoming/finished heats, top 10, division leaders, sponsor slides)")
    public ResponseEntity<BroadcastOverlayPayload> getOverlayPayload() {
        return ResponseEntity.ok(broadcastService.getOverlayPayload());
    }

    @GetMapping("/broadcast/slides")
    @Operation(summary = "List sponsor and custom broadcast slides")
    public ResponseEntity<List<SlideResponse>> getSlides(@RequestParam(defaultValue = "false") boolean activeOnly) {
        return ResponseEntity.ok(broadcastService.getAllSlides(activeOnly));
    }

    @PostMapping("/broadcast/slides")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Create a sponsor or custom broadcast slide")
    public ResponseEntity<SlideResponse> createSlide(@Valid @RequestBody SlideRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(broadcastService.createSlide(request));
    }

    @PutMapping("/broadcast/slides/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Update a broadcast slide")
    public ResponseEntity<SlideResponse> updateSlide(@PathVariable Long id, @Valid @RequestBody SlideRequest request) {
        return ResponseEntity.ok(broadcastService.updateSlide(id, request));
    }

    @DeleteMapping("/broadcast/slides/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete a broadcast slide")
    public ResponseEntity<Void> deleteSlide(@PathVariable Long id) {
        broadcastService.deleteSlide(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/speaker/heat/{heatId}")
    @Operation(summary = "Get enriched Host/Speaker commentary briefing for a heat (athlete bios, PR highlights, current ranks, prior workout placements)")
    public ResponseEntity<SpeakerHeatBriefing> getSpeakerHeatBriefing(@PathVariable Long heatId) {
        return ResponseEntity.ok(broadcastService.getSpeakerHeatBriefing(heatId));
    }
}
