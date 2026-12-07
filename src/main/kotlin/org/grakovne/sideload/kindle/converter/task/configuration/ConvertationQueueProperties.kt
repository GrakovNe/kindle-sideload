package org.grakovne.sideload.kindle.converter.task.configuration

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.time.Duration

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

    /**
     * How long a task whose download keeps failing transiently is retried before it is given
     * up on (FAILED, the user is asked to send the file again).
     *
     * The window is anchored at the task's creation — the moment its download link was
     * generated. Telegram guarantees such a link for at least an hour, so a transient failure
     * that outlives the window is permanent in practice: an expired link answers with a 404
     * (a terminal case on its own), but a broken network path or a corrupt URL never does, and
     * without the window such a task would be retried forever — churning the queue every
     * couple of seconds and, because the log appender forwards every WARN to the superusers,
     * spamming them. The default covers any observed Telegram outage (minutes) with a wide
     * margin.
     */
    var downloadRetryMaxAge: Duration = Duration.ofHours(2)
}
