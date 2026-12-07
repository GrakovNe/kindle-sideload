package org.grakovne.sideload.kindle.converter.task.configuration

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.time.Duration

@Configuration
@ConfigurationProperties(prefix = "converter.queue")
class ConvertationQueueProperties {

    // fbc is single-threaded and needs 150-230 MB RSS, and the machine saturates at about
    // 4-8 concurrent conversions; tasks beyond the cap wait in the database queue
    var maxConcurrentConversions: Int = minOf(Runtime.getRuntime().availableProcessors(), 8)

    // retry budget for a transiently failing download before the task is given up on;
    // anchored at creation — the moment the Telegram download link was generated, and such
    // a link is guaranteed valid for at least an hour
    var downloadRetryMaxAge: Duration = Duration.ofHours(2)

    // pause before a transiently failing task may be claimed again: the poll is oldest-first,
    // so without it a group of failing tasks would starve the healthy ones; per-instance,
    // the database claim stays the arbitration between pollers
    var downloadRetryBackOff: Duration = Duration.ofSeconds(30)
}
