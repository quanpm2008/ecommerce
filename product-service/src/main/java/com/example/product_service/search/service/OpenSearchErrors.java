package com.example.product_service.search.service;

import org.opensearch.client.opensearch._types.OpenSearchException;
import org.opensearch.client.transport.httpclient5.ResponseException;

/**
 * Normalizes HTTP status extraction across {@link OpenSearchException} and Apache HttpClient 5 {@link ResponseException}.
 */
final class OpenSearchErrors {

    private OpenSearchErrors() {
    }

    static int statusCode(Throwable failure) {
        Throwable cursor = failure;
        while (cursor != null) {
            if (cursor instanceof OpenSearchException osEx) {
                return osEx.status();
            }
            if (cursor instanceof ResponseException respEx) {
                return respEx.status();
            }
            cursor = cursor.getCause();
        }
        return -1;
    }

    static boolean isConflictOrNotFound(Throwable failure, int... expectedStatuses) {
        int code = statusCode(failure);
        for (int expected : expectedStatuses) {
            if (code == expected) {
                return true;
            }
        }
        return false;
    }
}
