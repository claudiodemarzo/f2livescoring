package org.demarzo.f2livescoring.dto;

import java.util.List;

public final class CsvDtos {

    private CsvDtos() {
    }

    public record CsvImportResult(
            int totalRows,
            int importedCount,
            int skippedCount,
            List<String> errors
    ) {
    }
}
