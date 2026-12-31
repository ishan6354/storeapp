package com.stranger.application.authentication.service;

import com.stranger.application.ai.usage.service.AiUsageBudgetBootstrapService;
import com.stranger.application.authentication.domain.User;
import com.stranger.application.authentication.repository.UserRepository;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persists a new user and initializes the user's AI usage budgets
 * in an independent transaction.
 *
 * REQUIRES_NEW ensures that a database uniqueness violation
 * rolls back this transaction without marking the calling
 * registration transaction as rollback-only.
 */
@Service
@RequiredArgsConstructor
public class UserRegistrationWriter {

    private final UserRepository userRepository;

    private final AiUsageBudgetBootstrapService aiUsageBudgetBootstrapService;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void create(User user) {

        // Flush immediately so uniqueness violations are detected
        // before this method returns.
        userRepository.saveAndFlush(user);

        // Create the user's embedding and LLM budgets in the same
        // transaction as user creation.
        //
        // If budget creation fails, the user creation also rolls back.
        aiUsageBudgetBootstrapService.ensureUserBudgets(user.getId());
    }
}