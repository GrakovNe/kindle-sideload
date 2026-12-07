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
     * up on (FAILED, the user is notified of the failure).
     *
     * The window is anchored at the task's creation — the moment its download link was
     * generated. Telegram guarantees such a link for at least an hour, so a transient failure
     * that outlives the window is permanent in practice: an expired link answers with a 404
     * (a terminal case on its own), but a broken network path or a corrupt URL never does, and
     * without the window such a task would be retried forever — churning the queue every
     * couple of seconds and, because the log appender forwards every WARN to the superusers,
     * spamming them. The default covers any observed Telegram outage (minutes) with a wide
     * margin. A task that waited long in a congested queue therefore retries for less
     * time than one processed immediately; with the queue drained by the cap's own
     * throughput this only matters during an outage that outlasts the window.
     */
    var downloadRetryMaxAge: Duration = Duration.ofHours(2)

    /**
     * How long a task whose download just failed transiently waits before the poll may
     * claim it again.
     *
     * The poll is oldest-first, so a failing task released for the next poll would be
     * claimed before the healthy tasks behind it on every cycle; a group of failing tasks
     * (a file corrupt in the database, a persistent per-file server error) would then
     * hold every concurrency slot and starve the healthy ones until the retry window
     * burns them out. The delay bounds a failing task's slot occupancy to a few percent
     * even as a group, at the cost of a delayed start after a Telegram outage ends.
     *
     * The pacing is per-instance: with several pollers (a rolling deploy) each instance
     * paces its own claims and the database claim stays the only arbitration — the
     * protection degrades to a doubled retry frequency, it does not break.
     */
    var downloadRetryBackOff: Duration = Duration.ofSeconds(30)
}
