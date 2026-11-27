package com.aptos.ledger.application.service;

public record RebuildResult(String beforeHash, String afterHash, boolean matched, long eventsReplayed) {}
