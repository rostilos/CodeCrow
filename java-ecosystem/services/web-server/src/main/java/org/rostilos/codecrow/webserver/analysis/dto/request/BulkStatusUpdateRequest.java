package org.rostilos.codecrow.webserver.analysis.dto.request;

import jakarta.validation.constraints.NotNull;

import java.util.List;

public record BulkStatusUpdateRequest(@NotNull List<Long> issueIds, boolean isResolved, String comment) {
}
