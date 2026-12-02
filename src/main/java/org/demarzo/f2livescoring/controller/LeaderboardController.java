package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.DivisionLeaderSummary;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.DivisionLeaderboardResponse;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.CsvService;
import org.demarzo.f2livescoring.service.LeaderboardService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/api/v1/leaderboard")
@RequiredArgsConstructor
@Tag(name = "Leaderboard", description = "Real-time division leaderboards, multi-score rankings, tiebreaks, cuts, freeze/reveal, and CSV export")
public class LeaderboardController {

    private final LeaderboardService leaderboardService;
    private final CsvService csvService;

    @GetMapping("/division/{divisionId}")
    @Operation(summary = "Get division leaderboard (respects freeze & reveal for public; staff may pass includeUnpublished=true)")
    public ResponseEntity<DivisionLeaderboardResponse> getDivisionLeaderboard(
            @PathVariable Long divisionId,
            @RequestParam(defaultValue = "false") boolean includeUnpublished
    ) {
        boolean staffUnpublished = includeUnpublished && AuthContext.current().atLeast(Role.JUDGE);
        return ResponseEntity.ok(leaderboardService.getDivisionLeaderboard(divisionId, staffUnpublished));
    }

    @GetMapping("/leaders")
    @Operation(summary = "Get current leader summary across all active divisions")
    public ResponseEntity<List<DivisionLeaderSummary>> getDivisionLeaders(
            @RequestParam(defaultValue = "false") boolean includeUnpublished
    ) {
        boolean staffUnpublished = includeUnpublished && AuthContext.current().atLeast(Role.JUDGE);
        return ResponseEntity.ok(leaderboardService.getDivisionLeaders(staffUnpublished));
    }

    @GetMapping(value = "/division/{divisionId}/export-csv", produces = "text/csv")
    @Operation(summary = "Export division leaderboard to CSV")
    public ResponseEntity<byte[]> exportDivisionLeaderboardCsv(
            @PathVariable Long divisionId,
            @RequestParam(defaultValue = "false") boolean includeUnpublished
    ) {
        boolean staffUnpublished = includeUnpublished && AuthContext.current().atLeast(Role.JUDGE);
        String csv = csvService.exportLeaderboardCsv(divisionId, staffUnpublished);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"leaderboard-division-" + divisionId + ".csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }
}
