package com.stranger.application.service;

public enum ObjectAvailabilityStatus {

    // Every chunk has the required number of healthy replicas.
    HEALTHY,

    // Every chunk has at least one healthy copy, but replication is below target.
    DEGRADED,

    // At least one chunk has replicas on currently unreachable nodes.
    TEMPORARILY_UNAVAILABLE,

    // At least one chunk has no verified usable copy, but permanent loss
    // has not been established.
    NO_VERIFIED_COPY,

    // At least one chunk has every recorded replica confirmed missing or corrupt.
    CONFIRMED_LOSS
}
