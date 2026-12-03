package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.HeatDtos.*;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.CsvService;
import org.demarzo.f2livescoring.service.HeatService;
import org.demarzo.f2livescoring.service.LiveJudgingService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/api/v1/heats")
@RequiredArgsConstructor
@Tag(name = "Heats & Live Timer", description = "Heat scheduling, automated seeding generator, lane management, server-synchronized timer, live judging updates, and heat sheet CSV")
public class HeatController {

    private final HeatService heatService;
    private final LiveJudgingService liveJudgingService;
    private final CsvService csvService;

    @GetMapping
    @Operation(summary = "List heats (filterable by workoutId, arenaId, divisionId)")
    public ResponseEntity<List<HeatResponse>> findAll(
            @RequestParam(required = false) Long workoutId,
            @RequestParam(required = false) Long arenaId,
            @RequestParam(required = false) Long divisionId
    ) {
        return ResponseEntity.ok(heatService.findAll(workoutId, arenaId, divisionId));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get heat details, live timer state, and lanes")
    public ResponseEntity<HeatResponse> findById(@PathVariable Long id) {
        return ResponseEntity.ok(heatService.findById(id));
    }

    @GetMapping("/{id}/live")
    @Operation(summary = "Get live state of a heat (timer elapsed ms + real-time lane ranks and rep progress)")
    public ResponseEntity<HeatResponse> getLiveState(@PathVariable Long id) {
        return ResponseEntity.ok(heatService.findById(id));
    }

    @PostMapping
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Manually create a heat on an arena")
    public ResponseEntity<HeatResponse> create(@Valid @RequestBody HeatRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(heatService.create(request));
    }

    @PutMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Update heat metadata or schedule")
    public ResponseEntity<HeatResponse> update(@PathVariable Long id, @Valid @RequestBody HeatRequest request) {
        return ResponseEntity.ok(heatService.update(id, request));
    }

    @DeleteMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete a heat")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        heatService.delete(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/generate")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Automatically generate heats for a workout with leaderboard seeding, center-lane placement, and optional judge pairing")
    public ResponseEntity<List<HeatResponse>> generateHeats(@Valid @RequestBody GenerateHeatsRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(heatService.generateHeats(request));
    }

    @PostMapping("/shift-schedule")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Bulk shift heat start times by +/- minutes in case of event delays")
    public ResponseEntity<List<HeatResponse>> shiftSchedule(@Valid @RequestBody ShiftScheduleRequest request) {
        return ResponseEntity.ok(heatService.shiftSchedule(request));
    }

    @PutMapping("/{heatId}/lanes/{laneNumber}")
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Assign or clear participant and judge on a heat lane")
    public ResponseEntity<HeatResponse> assignLane(
            @PathVariable Long heatId,
            @PathVariable int laneNumber,
            @RequestBody AssignLaneRequest request
    ) {
        return ResponseEntity.ok(heatService.assignLane(heatId, laneNumber, request));
    }

    @PostMapping("/swap-lanes")
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Swap participants between two heat lanes (same or different heats)")
    public ResponseEntity<List<HeatResponse>> swapLanes(@Valid @RequestBody SwapLanesRequest request) {
        return ResponseEntity.ok(heatService.swapLanes(request));
    }

    @PostMapping("/{heatId}/timer/{action}")
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Control server-synchronized heat timer (warmup, start, running, pause, resume, stop, complete, reset)")
    public ResponseEntity<HeatResponse> controlTimer(
            @PathVariable Long heatId,
            @PathVariable String action,
            @RequestParam(required = false) Integer countdownSeconds
    ) {
        return ResponseEntity.ok(heatService.controlTimer(heatId, action, countdownSeconds));
    }

    @PostMapping("/{heatId}/lanes/{laneNumber}/live-update")
    @RequireRole(Role.JUDGE)
    @Operation(summary = "Push real-time rep-by-rep / movement / round / no-rep / weight / finish update for a lane")
    public ResponseEntity<HeatResponse> updateLaneLive(
            @PathVariable Long heatId,
            @PathVariable int laneNumber,
            @Valid @RequestBody LiveLaneUpdateRequest request
    ) {
        return ResponseEntity.ok(liveJudgingService.updateLaneLive(heatId, laneNumber, request));
    }

    @GetMapping(value = "/export-csv", produces = "text/csv")
    @Operation(summary = "Export printable heat sheets to CSV")
    public ResponseEntity<byte[]> exportHeatSheetCsv(
            @RequestParam(required = false) Long workoutId,
            @RequestParam(required = false) Long arenaId
    ) {
        String csv = csvService.exportHeatSheetCsv(workoutId, arenaId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"heat-sheet.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }
}
