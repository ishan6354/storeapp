package com.stranger.application.storage;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.Resource;

/**
 * Associates temporary download resources with their HTTP request.
 */
public final class DownloadResourceCleanup {

    private static final String REQUEST_ATTRIBUTE =
            DownloadResourceCleanup.class.getName() + ".RESOURCE";

    private DownloadResourceCleanup() {
    }

    public static void register(
            HttpServletRequest request,
            Resource resource
    ) {

        if (resource instanceof RequestCompletionCleanup cleanup) {
            request.setAttribute(REQUEST_ATTRIBUTE, cleanup);
        }
    }

    public static RequestCompletionCleanup take(
            HttpServletRequest request
    ) {

        Object registered = request.getAttribute(REQUEST_ATTRIBUTE);

        request.removeAttribute(REQUEST_ATTRIBUTE);

        if (registered instanceof RequestCompletionCleanup cleanup) {
            return cleanup;
        }

        return null;
    }
}