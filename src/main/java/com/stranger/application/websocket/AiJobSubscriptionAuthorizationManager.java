package com.stranger.application.websocket;

import com.stranger.application.ai.repository.AiJobRepository;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.messaging.access.intercept.MessageAuthorizationContext;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
public class AiJobSubscriptionAuthorizationManager
        implements AuthorizationManager<MessageAuthorizationContext<?>> {

    private final AiJobRepository aiJobRepository;

    @Override
    public AuthorizationDecision authorize(
            Supplier<? extends Authentication> authenticationSupplier,
            MessageAuthorizationContext<?> context
    ) {

        // Get the currently authenticated WebSocket user.
        Authentication authentication = authenticationSupplier.get();

        // Reject unauthenticated users and unexpected principal types.
        if (authentication == null
                || !authentication.isAuthenticated()
                || !(authentication.getPrincipal()
                instanceof StoreAppUserPrincipal principal)) {

            return new AuthorizationDecision(false);
        }

        // Extract the job UUID from /topic/ai-jobs/{jobId}.
        String jobIdValue = context.getVariables().get("jobId");

        if (jobIdValue == null) {
            return new AuthorizationDecision(false);
        }

        // Convert the destination variable into a UUID.
        UUID jobId;

        try {
            jobId = UUID.fromString(jobIdValue);
        } catch (IllegalArgumentException exception) {
            return new AuthorizationDecision(false);
        }

        // Check ownership using both the job ID and authenticated user ID.
        boolean ownsJob = aiJobRepository.findByIdAndOwnerId(
                jobId,
                principal.userId()
        ).isPresent();

        // Only the owner is allowed to subscribe.
        return new AuthorizationDecision(ownsJob);
    }
}