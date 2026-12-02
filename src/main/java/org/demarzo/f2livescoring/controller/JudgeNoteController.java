package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteRequest;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteResponse;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.JudgeNoteService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/judge-notes")
@RequireRole(Role.JUDGE)
@RequiredArgsConstructor
@Tag(name = "Judge Notes", description = "Private collaboration channel for judges and head judges")
public class JudgeNoteController {

    private final JudgeNoteService judgeNoteService;

    @GetMapping
    @Operation(summary = "List private judge notes (filterable by workoutId or heatId)")
    public ResponseEntity<List<JudgeNoteResponse>> findAll(
            @RequestParam(required = false) Long workoutId,
            @RequestParam(required = false) Long heatId
    ) {
        return ResponseEntity.ok(judgeNoteService.findAll(workoutId, heatId));
    }

    @PostMapping
    @Operation(summary = "Post a private judge note and broadcast on /topic/judge-notes")
    public ResponseEntity<JudgeNoteResponse> create(@Valid @RequestBody JudgeNoteRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(judgeNoteService.create(request));
    }

    @DeleteMapping("/{id}")
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Delete a judge note")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        judgeNoteService.delete(id);
        return ResponseEntity.noContent().build();
    }
}
