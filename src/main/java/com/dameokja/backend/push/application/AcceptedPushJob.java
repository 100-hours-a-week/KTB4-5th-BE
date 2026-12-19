package com.dameokja.backend.push.application;

import java.time.LocalDateTime;

public record AcceptedPushJob(LeasedJob job, LocalDateTime acceptedAt) {
}
