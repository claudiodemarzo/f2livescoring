package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.WorkoutDtos.*;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.WorkoutService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/workouts")
@RequiredArgsConstructor
@Tag(name = "Workouts", description = "Multi-score workouts, blocks, movements, division cloning, reveal control, and competition cuts")
public class WorkoutController {

    private final WorkoutService workoutService;

    @GetMapping
    @Operation(summary = "List workouts (drafts visible only to staff when includeDrafts=true)")
    public ResponseEntity<List<WorkoutResponse>> findAll(
            @RequestParam(required = false) Long divisionId,
            @RequestParam(defaultValue = "false") boolean includeDrafts
    ) {
        return ResponseEntity.ok(workoutService.findAll(divisionId, includeDrafts));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get workout with all blocks and movements by ID")
    public ResponseEntity<WorkoutResponse> findById(@PathVariable Long id) {
        return ResponseEntity.ok(workoutService.findById(id));
    }

    @PostMapping
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Create a workout with ordered scored/unscored blocks and movements")
    public ResponseEntity<WorkoutResponse> create(@Valid @RequestBody WorkoutRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(workoutService.create(request));
    }

    @PutMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Replace/update a workout and its blocks")
    public ResponseEntity<WorkoutResponse> update(@PathVariable Long id, @Valid @RequestBody WorkoutRequest request) {
        return ResponseEntity.ok(workoutService.update(id, request));
    }

    @PatchMapping("/{id}/status")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Publish/archive a workout or toggle score reveal")
    public ResponseEntity<WorkoutResponse> updateStatus(
            @PathVariable Long id,
            @RequestBody WorkoutStatusRequest request
    ) {
        return ResponseEntity.ok(workoutService.updateStatus(id, request));
    }

    @PostMapping("/{id}/clone")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Clone a workout (with all blocks and movements) to another division")
    public ResponseEntity<WorkoutResponse> cloneToDivision(
            @PathVariable Long id,
            @Valid @RequestBody CloneWorkoutRequest request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED).body(workoutService.cloneToDivision(id, request));
    }

    @PostMapping("/{id}/apply-cut")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Apply a competition cut after this workout: Top N advance, lower ranks are marked cut")
    public ResponseEntity<ApplyCutResponse> applyCut(
            @PathVariable Long id,
            @Valid @RequestBody ApplyCutRequest request
    ) {
        return ResponseEntity.ok(workoutService.applyCut(id, request));
    }

    @DeleteMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete a workout")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        workoutService.delete(id);
        return ResponseEntity.noContent().build();
    }
}
