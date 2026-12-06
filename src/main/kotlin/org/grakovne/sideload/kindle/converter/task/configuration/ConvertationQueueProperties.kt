package org.grakovne.sideload.kindle.converter.task.configuration

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration

@Configuration
@ConfigurationProperties(prefix = "converter.queue")
class ConvertationQueueProperties {

    /**
     * How many fbc processes may run at the same time; tasks beyond the cap wait in the queue
     * (their ACTIVE status in the database is the queue).
     *
     * fbc is single-threaded and needs 150-230 MB of RSS per process. Measurements showed the
     * machine saturates at about 4-8 concurrent conversions: beyond that point the total
     * throughput stops growing and only the per-user latency and the memory footprint do.
     * The default is therefore capped at 8 even on machines with more logical processors —
     * on a many-core host the uncapped default would allow dozens of processes (~5-7 GB of
     * RSS at peak on 32 cores), which is exactly the memory risk this cap is meant to limit.
     * Lower it towards the physical core count when per-user latency matters more than
     * throughput.
     */
    var maxConcurrentConversions: Int = minOf(Runtime.getRuntime().availableProcessors(), 8)
}
