package com.example.businessapplication.service;

import com.example.businessapplication.domain.ApplicationNoGenerator;
import com.example.businessapplication.domain.ApplicationStatus;
import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.repository.BusinessApplicationRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/**
 * Inner transactional bean of the submission flow (design.md D5; tasks 5.1).
 *
 * <p>One invocation does exactly one round: generate an application number, assemble the
 * {@link BusinessApplication} and INSERT it, then return. Exceptions propagate untouched —
 * the retry loop lives in {@link ApplicationSubmitService}, which calls this bean <b>across
 * the bean boundary</b> so that {@code REQUIRES_NEW} (applied by the proxy on this method)
 * actually suspends the caller and gives every retry round its own fresh transaction.
 * A {@code this}-call from the coordinator would bypass the proxy and silently share one
 * transaction.
 *
 * <p>{@code timeout = 30} is an annotation-level hardcode (D5), deliberately not a config
 * item — the five {@code idem.*} items are the whole set. Spring pushes it down as a
 * <b>statement-level cooperative timeout</b> (best-effort upper bound, not a DB-side
 * transaction kill); the D5 invariant is that
 * {@code idem.reconcile.older-than} (60s) is at least 2× this value.
 */
@Service
public class ApplicationSubmitTxService {

    private final ApplicationNoGenerator generator;
    private final BusinessApplicationRepository repository;

    public ApplicationSubmitTxService(ApplicationNoGenerator generator,
                                      BusinessApplicationRepository repository) {
        this.generator = generator;
        this.repository = repository;
    }

    /**
     * One insert round in its own transaction.
     *
     * @param userId      owner of the application (part of the {@code uk_user_idem} scope)
     * @param amount      request amount, already validated
     * @param idempotencyKey caller-supplied key, scoped by {@code userId}
     * @param fingerprint normalized request fingerprint (D2)
     * @return the flushed entity
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 30)
    public BusinessApplication submitInNewTransaction(Long userId,
                                                      BigDecimal amount,
                                                      String idempotencyKey,
                                                      String fingerprint) {
        String applicationNo = generator.generate();
        BusinessApplication entity = new BusinessApplication(
                applicationNo, userId, amount, ApplicationStatus.PENDING, idempotencyKey, fingerprint);
        return repository.saveAndFlush(entity);
    }
}
