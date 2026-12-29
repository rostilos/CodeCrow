package org.rostilos.codecrow.webserver.analysis.dto.response;

import org.rostilos.codecrow.webserver.analysis.dto.request.BulkStatusUpdateRequest;

import java.util.List;
import java.util.Set;

public record BulkStatusUpdateResponse(int successCount, int failureCount, List<Long> failedIds, String newStatus) {
    public static BulkStatusUpdateResponse from(BulkStatusUpdateRequest request, Set<Long> updatedIds) {
        var failed = request.issueIds().stream().filter(id -> !updatedIds.contains(id)).toList();
        return new BulkStatusUpdateResponse(request.issueIds().size() - failed.size(), failed.size(), failed,
                request.isResolved() ? "resolved" : "open");
    }
}
