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
     * Defaults to the number of available processors; lower it towards the physical core count
     * when per-user latency matters more than throughput.
     *
     * Note for machines with many logical cores: the default allows one fbc process per logical
     * processor, i.e. 32 cores would mean up to 32 processes (~5-7 GB of RSS at peak). Set
     * converter.queue.max-concurrent-conversions explicitly there — the measurements suggest
     * 4-8 regardless of the core count.
     */
    var maxConcurrentConversions: Int = Runtime.getRuntime().availableProcessors()
}
