package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.ScoreDtos.*;
import org.demarzo.f2livescoring.model.ScoreStatus;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.CsvService;
import org.demarzo.f2livescoring.service.ScoreService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/api/v1/scores")
@RequiredArgsConstructor
@Tag(name = "Scores & Audit", description = "Score submission, athlete PIN confirmation, Head Judge validation/locking, audit log, and CSV export")
public class ScoreController {

    private final ScoreService scoreService;
    private final CsvService csvService;

    @GetMapping
    @Operation(summary = "Query scores by workout, block, participant, division, or status")
    public ResponseEntity<List<ScoreResponse>> findAll(
            @RequestParam(required = false) Long workoutId,
            @RequestParam(required = false) Long workoutBlockId,
            @RequestParam(required = false) Long participantId,
            @RequestParam(required = false) Long divisionId,
            @RequestParam(required = false) ScoreStatus status
    ) {
        return ResponseEntity.ok(scoreService.findAll(workoutId, workoutBlockId, participantId, divisionId, status));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get score details by ID")
    public ResponseEntity<ScoreResponse> findById(@PathVariable Long id) {
        return ResponseEntity.ok(scoreService.findById(id));
    }

    @PostMapping
    @RequireRole(Role.JUDGE)
    @Operation(summary = "Submit or update an official score for a participant on a scored workout block")
    public ResponseEntity<ScoreResponse> submitOrUpdate(@Valid @RequestBody SubmitScoreRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(scoreService.submitOrUpdate(request));
    }

    @PostMapping("/{id}/confirm")
    @Operation(summary = "Confirm a submitted score using the participant's confirmation PIN (or Head Judge staff override)")
    public ResponseEntity<ScoreResponse> confirm(
            @PathVariable Long id,
            @RequestBody ConfirmScoreRequest request
    ) {
        return ResponseEntity.ok(scoreService.confirmByAthlete(id, request));
    }

    @PostMapping("/{id}/validate")
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Validate a score so it counts on the official leaderboard")
    public ResponseEntity<ScoreResponse> validate(
            @PathVariable Long id,
            @RequestBody(required = false) ScoreStatusActionRequest request
    ) {
        return ResponseEntity.ok(scoreService.validateScore(id, request));
    }

    @PostMapping("/{id}/lock")
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Lock a score against further judge edits or appeals")
    public ResponseEntity<ScoreResponse> lock(
            @PathVariable Long id,
            @RequestBody(required = false) ScoreStatusActionRequest request
    ) {
        return ResponseEntity.ok(scoreService.lockScore(id, request));
    }

    @GetMapping("/{id}/audit")
    @RequireRole(Role.JUDGE)
    @Operation(summary = "Get complete immutable audit history for a score")
    public ResponseEntity<List<ScoreAuditLogResponse>> getAuditLog(@PathVariable Long id) {
        return ResponseEntity.ok(scoreService.getAuditLog(id));
    }

    @GetMapping(value = "/export-csv", produces = "text/csv")
    @Operation(summary = "Export all scores of a workout to CSV")
    public ResponseEntity<byte[]> exportWorkoutScoresCsv(@RequestParam Long workoutId) {
        String csv = csvService.exportWorkoutScoresCsv(workoutId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"workout-" + workoutId + "-scores.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }
}
