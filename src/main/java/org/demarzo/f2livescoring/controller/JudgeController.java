package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.JudgeDtos.JudgeRequest;
import org.demarzo.f2livescoring.dto.JudgeDtos.JudgeResponse;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.JudgeService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/judges")
@RequiredArgsConstructor
@Tag(name = "Judges", description = "Judge roster management and judge code lookup")
public class JudgeController {

    private final JudgeService judgeService;

    @GetMapping
    @RequireRole(Role.JUDGE)
    @Operation(summary = "List judges")
    public ResponseEntity<List<JudgeResponse>> findAll(@RequestParam(defaultValue = "false") boolean activeOnly) {
        return ResponseEntity.ok(judgeService.findAll(activeOnly));
    }

    @GetMapping("/{id}")
    @RequireRole(Role.JUDGE)
    @Operation(summary = "Get judge by ID")
    public ResponseEntity<JudgeResponse> findById(@PathVariable Long id) {
        return ResponseEntity.ok(judgeService.findById(id));
    }

    @GetMapping("/by-code/{code}")
    @RequireRole(Role.JUDGE)
    @Operation(summary = "Lookup judge by code")
    public ResponseEntity<JudgeResponse> findByCode(@PathVariable String code) {
        return ResponseEntity.ok(judgeService.findByCode(code));
    }

    @PostMapping
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Create a judge")
    public ResponseEntity<JudgeResponse> create(@Valid @RequestBody JudgeRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(judgeService.create(request));
    }

    @PutMapping("/{id}")
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Update a judge")
    public ResponseEntity<JudgeResponse> update(@PathVariable Long id, @Valid @RequestBody JudgeRequest request) {
        return ResponseEntity.ok(judgeService.update(id, request));
    }

    @DeleteMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete a judge")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        judgeService.delete(id);
        return ResponseEntity.noContent().build();
    }
}
