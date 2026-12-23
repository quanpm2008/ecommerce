package com.example.product_service.common;

import org.slf4j.MDC;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Runs asynchronous I/O tasks on virtual threads while propagating Spring request attributes and SLF4J MDC.
 */
public final class RequestContextAsync {

    private static final ExecutorService EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private RequestContextAsync() {
    }

    public static <T> T await(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException failed) {
            if (failed.getCause() instanceof RuntimeException error) {
                throw error;
            }
            throw failed;
        }
    }

    public static <T> CompletableFuture<T> supplyAsync(Supplier<T> supplier) {
        RequestAttributes requestAttributes = RequestContextHolder.getRequestAttributes();
        Map<String, String> mdcContext = MDC.getCopyOfContextMap();
        return CompletableFuture.supplyAsync(() -> {
            RequestAttributes previousAttributes = RequestContextHolder.getRequestAttributes();
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            try {
                if (requestAttributes != null) {
                    RequestContextHolder.setRequestAttributes(requestAttributes);
                } else {
                    RequestContextHolder.resetRequestAttributes();
                }
                if (mdcContext != null) {
                    MDC.setContextMap(mdcContext);
                } else {
                    MDC.clear();
                }
                return supplier.get();
            } finally {
                if (previousAttributes != null) {
                    RequestContextHolder.setRequestAttributes(previousAttributes);
                } else {
                    RequestContextHolder.resetRequestAttributes();
                }
                if (previousMdc != null) {
                    MDC.setContextMap(previousMdc);
                } else {
                    MDC.clear();
                }
            }
        }, EXECUTOR);
    }
}
