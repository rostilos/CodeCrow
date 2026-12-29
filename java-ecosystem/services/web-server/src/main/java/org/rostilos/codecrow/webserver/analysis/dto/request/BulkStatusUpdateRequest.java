package org.rostilos.codecrow.webserver.analysis.dto.request;

import java.util.List;

public record BulkStatusUpdateRequest(List<Long> issueIds, boolean isResolved, String comment) {
}
