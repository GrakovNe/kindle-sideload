package org.grakovne.sideload.kindle.converter.task.configuration

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.time.Duration

@Configuration
@ConfigurationProperties(prefix = "converter.queue")
class ConvertationQueueProperties {

    var maxConcurrentConversions: Int = minOf(Runtime.getRuntime().availableProcessors(), 8)

    // anchored at creation — the moment the Telegram download link was generated
    var downloadRetryMaxAge: Duration = Duration.ofHours(2)

    // the poll is oldest-first, so failing tasks must be paced or they starve the healthy ones
    var downloadRetryBackOff: Duration = Duration.ofSeconds(30)
}
