package com.stranger.application.websocket;

import com.stranger.application.ai.repository.AiJobRepository;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.Message;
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

        Authentication authentication = authenticationSupplier.get();

        // Only authenticated StoreApp users may subscribe.
        if (authentication == null
                || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof StoreAppUserPrincipal principal)) {
            return new AuthorizationDecision(false);
        }

        String jobIdValue = context.getVariables().get("jobId");

        if (jobIdValue == null) {
            return new AuthorizationDecision(false);
        }

        UUID jobId;

        try {
            jobId = UUID.fromString(jobIdValue);
        } catch (IllegalArgumentException exception) {
            return new AuthorizationDecision(false);
        }

        // The job must belong to this user and must not be an internal job.
        boolean maySubscribe = aiJobRepository
                .findByIdAndOwnerId(jobId, principal.userId())
                .map(job -> job.getJobType() != null && !job.getJobType().isInternal())
                .orElse(false);

        return new AuthorizationDecision(maySubscribe);
    }
}
