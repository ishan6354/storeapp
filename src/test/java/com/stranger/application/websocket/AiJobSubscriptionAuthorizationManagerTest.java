package com.stranger.application.websocket;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobType;
import com.stranger.application.ai.repository.AiJobRepository;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.core.Authentication;
import org.springframework.security.messaging.access.intercept.MessageAuthorizationContext;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AiJobSubscriptionAuthorizationManagerTest {

    @Mock
    private AiJobRepository aiJobRepository;

    @Mock
    private MessageAuthorizationContext<?> context;

    @InjectMocks
    private AiJobSubscriptionAuthorizationManager authorizationManager;

    @Test
    void shouldAllowOwnerToSubscribeToPublicAiJob() {

        UUID userId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        Authentication authentication = authenticatedUser(userId);

        when(context.getVariables())
                .thenReturn(Map.of("jobId", jobId.toString()));

        AiJob job = mock(AiJob.class);
        when(job.getJobType()).thenReturn(AiJobType.DOCUMENT_INDEXING);

        when(aiJobRepository.findByIdAndOwnerId(jobId, userId))
                .thenReturn(Optional.of(job));

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> authentication,
                context
        );

        assertTrue(decision.isGranted());

        verify(aiJobRepository).findByIdAndOwnerId(jobId, userId);
    }

    @Test
    void shouldDenyOwnerToSubscribeToInternalImageAnalysisJob() {

        assertInternalJobSubscriptionDenied(AiJobType.IMAGE_ANALYSIS);
    }

    @Test
    void shouldDenyOwnerToSubscribeToInternalImageIndexingJob() {

        assertInternalJobSubscriptionDenied(AiJobType.IMAGE_INDEXING);
    }

    @Test
    void shouldDenyAnotherUsersJob() {

        UUID userId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        Authentication authentication = authenticatedUser(userId);

        when(context.getVariables())
                .thenReturn(Map.of("jobId", jobId.toString()));

        when(aiJobRepository.findByIdAndOwnerId(jobId, userId))
                .thenReturn(Optional.empty());

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> authentication,
                context
        );

        assertFalse(decision.isGranted());
    }

    @Test
    void shouldDenyUnauthenticatedUser() {

        Authentication authentication = mock(Authentication.class);

        when(authentication.isAuthenticated()).thenReturn(false);

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> authentication,
                context
        );

        assertFalse(decision.isGranted());

        verifyNoInteractions(aiJobRepository);
    }

    @Test
    void shouldDenyUnexpectedPrincipalType() {

        Authentication authentication = mock(Authentication.class);

        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getPrincipal()).thenReturn("unexpected-principal");

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> authentication,
                context
        );

        assertFalse(decision.isGranted());

        verifyNoInteractions(aiJobRepository);
    }

    @Test
    void shouldDenyMissingJobId() {

        UUID userId = UUID.randomUUID();

        Authentication authentication = authenticatedUser(userId);

        when(context.getVariables()).thenReturn(Map.of());

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> authentication,
                context
        );

        assertFalse(decision.isGranted());

        verifyNoInteractions(aiJobRepository);
    }

    @Test
    void shouldDenyInvalidJobId() {

        UUID userId = UUID.randomUUID();

        Authentication authentication = authenticatedUser(userId);

        when(context.getVariables())
                .thenReturn(Map.of("jobId", "not-a-valid-uuid"));

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> authentication,
                context
        );

        assertFalse(decision.isGranted());

        verifyNoInteractions(aiJobRepository);
    }

    @Test
    void shouldDenyNullAuthentication() {

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> null,
                context
        );

        assertFalse(decision.isGranted());

        verifyNoInteractions(aiJobRepository);
    }

    private void assertInternalJobSubscriptionDenied(AiJobType jobType) {

        UUID userId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        Authentication authentication = authenticatedUser(userId);

        when(context.getVariables())
                .thenReturn(Map.of("jobId", jobId.toString()));

        AiJob job = mock(AiJob.class);
        when(job.getJobType()).thenReturn(jobType);

        // Even though the job belongs to this user, internal jobs are private.
        when(aiJobRepository.findByIdAndOwnerId(jobId, userId))
                .thenReturn(Optional.of(job));

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> authentication,
                context
        );

        assertFalse(decision.isGranted());

        verify(aiJobRepository).findByIdAndOwnerId(jobId, userId);
    }

    // Creates an authenticated principal representing a specific user.
    private Authentication authenticatedUser(UUID userId) {

        StoreAppUserPrincipal principal = new StoreAppUserPrincipal(
                userId,
                "test@example.com",
                "password-hash",
                null,
                true
        );

        Authentication authentication = mock(Authentication.class);

        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getPrincipal()).thenReturn(principal);

        return authentication;
    }
}
