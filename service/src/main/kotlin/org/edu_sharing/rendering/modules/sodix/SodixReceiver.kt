package org.edu_sharing.rendering.modules.sodix

import org.edu_sharing.rendering.utils.LogSanitizer
import tools.jackson.databind.ObjectMapper
import org.edu_sharing.rendering.core.ErrorStrings.GENERIC_CONVERSION_ERROR
import org.edu_sharing.rendering.core.annotation.ConditionalOnConverter
import org.edu_sharing.rendering.modules.ModuleRegistry
import org.edu_sharing.rendering.renderingJob.MainJobLogic
import org.edu_sharing.rendering.renderingJob.entity.RenderingJob
import org.edu_sharing.rendering.renderingJob.entity.RenderingJobStatus
import org.edu_sharing.rendering.renderingJob.entity.SubJobStatus
import org.edu_sharing.rendering.renderingJob.repository.RenderingJobRepository
import org.edu_sharing.rendering.renderingJob.queue.AsyncAckDispatcher
import org.edu_sharing.rendering.renderingJob.repository.SubJobRepository
import com.rabbitmq.client.Channel
import org.slf4j.LoggerFactory
import org.springframework.amqp.rabbit.annotation.Exchange
import org.springframework.amqp.rabbit.annotation.Argument
import org.springframework.amqp.rabbit.annotation.Queue
import org.springframework.amqp.rabbit.annotation.QueueBinding
import org.springframework.amqp.rabbit.annotation.RabbitListener
import org.springframework.amqp.support.AmqpHeaders
import org.springframework.http.HttpStatus
import org.springframework.messaging.handler.annotation.Header
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.util.HtmlUtils
import java.time.Instant

@Component
@ConditionalOnConverter
class SodixReceiver(
    private val sodixService: SodixApiCallerService,
    private val renderingJobRepository: RenderingJobRepository,
    private val subJobRepository: SubJobRepository,
    private val mainJobLogic: MainJobLogic,
    private val moduleRegistry: ModuleRegistry,
    private val asyncAckDispatcher: AsyncAckDispatcher
) {
    private val log = LoggerFactory.getLogger(SodixReceiver::class.java)

    @RabbitListener(
        bindings = [
            QueueBinding(
                value = Queue(
                    name = "#{sodixQueueProperties.name}",
                    durable = "true",
                    arguments = [Argument(
                        name = "x-queue-type",
                        value = "#{sodixQueueProperties.queueTypeArgument}"
                    )]
                ),
                exchange = Exchange(name = "#{queueProperties.topicExchange}", type = "topic"),
                key = ["#{sodixQueueProperties.key}"]
            )
        ], containerFactory = "sodixRemoteListenerContainerFactory",
        concurrency = "#{sodixQueueProperties.effectiveConcurrency}"
    )
    fun receiveMessage(
        message: SodixJobMessage,
        channel: Channel,
        @Header(AmqpHeaders.DELIVERY_TAG) deliveryTag: Long,
        @Header(AmqpHeaders.CONSUMER_QUEUE) queue: String,
    ) {
        asyncAckDispatcher.dispatch(channel, deliveryTag, queue) { process(message) }
    }

    private fun process(message: SodixJobMessage) {
        log.debug("Received Sodix job message for jobId ${message.id}, nodeId ${message.nodeId}, identifier ${message.identifier}")
        var jobEntry = mainJobLogic.getMainJobEntry(message.id)
        if (jobEntry == null || jobEntry.subJobs.isEmpty()) {
            log.error(if (jobEntry == null) "No job entry with id {}"
            else "Job entry with id {} has no sub jobs" , message.id)
            return
        }
        log.debug("Processing Sodix job ${message.id}, isPaidMedia ${message.isPaidMedia}")
        var playoutUrlSubJob = jobEntry.subJobs.first { it.quality == 0}
        // RabbitMQ is at-least-once: guard against re-processing a redelivered message (e.g. the ack for
        // an already-finished lookup was lost), which would re-run the (costly) Sodix API call.
        if (playoutUrlSubJob.status != SubJobStatus.QUEUED) {
            log.debug("Sodix job {} already past QUEUED (sub-job {}); dropping redelivered message", message.id, playoutUrlSubJob.status)
            return
        }
        jobEntry.status = RenderingJobStatus.PROCESSING
        jobEntry.processingStartedTimestamp = System.currentTimeMillis()
        jobEntry = renderingJobRepository.save(jobEntry)
        playoutUrlSubJob.status = SubJobStatus.PROCESSING
        playoutUrlSubJob.processingStartedDate = Instant.now()
        playoutUrlSubJob = subJobRepository.save(playoutUrlSubJob)
        // As the legacy plugin did: a free medium whose mimetype is not played out (e.g. a link to a web page,
        // text/html) links to the node's own ccm:wwwurl, never to the SODIX player - SODIX hands out a playout
        // window for it, but the player only shows "Failed to resolve webviewer type". SODIX is still asked
        // for its download link, which the legacy plugin offered for such a medium as well.
        val nodeLink = nodeOwnLink(message, jobEntry)
        try {
            val (playoutUrl, downloadUrl) = sodixService.getContentUrl(
                sodixJobMessage = message,
                module = moduleRegistry.getRenderModule(jobEntry.module),
                repoId = jobEntry.repoId,
            )
            log.debug("Sodix content URL retrieved for job ${message.id}, marking sub-job as FINISHED (node's own link: ${nodeLink != null})")
            playoutUrlSubJob.status = SubJobStatus.FINISHED
            playoutUrlSubJob.finishedDate = Instant.now()
            playoutUrlSubJob.message = nodeLink ?: playoutUrl
            playoutUrlSubJob.additionalData = downloadUrl?.let { mapOf("downloadUrl" to it) }
            subJobRepository.save(playoutUrlSubJob)
        } catch (exception: Exception) {
            if (nodeLink != null) {
                // Nothing of SODIX is shown for such a medium, so its failure costs only the download link.
                log.warn(
                    "Sodix lookup failed for job ${message.id} (mimetype ${jobEntry.mimeType}, not played out), " +
                        "offering the node's own link: ${LogSanitizer.sanitize(exception.message)}"
                )
                playoutUrlSubJob.status = SubJobStatus.FINISHED
                playoutUrlSubJob.finishedDate = Instant.now()
                playoutUrlSubJob.message = nodeLink
                playoutUrlSubJob.additionalData = null
                subJobRepository.save(playoutUrlSubJob)
                mainJobLogic.processMainJob(message.id)
                return
            }
            log.error(LogSanitizer.sanitize(exception.message), LogSanitizer.sanitize(exception))
            val objectMapper = ObjectMapper()
            var userMessage = GENERIC_CONVERSION_ERROR
            if (exception is WebClientResponseException && exception.statusCode == HttpStatus.BAD_GATEWAY) {
                userMessage = try {
                    val jsonNode = objectMapper.readTree(exception.responseBodyAsString)
                    jsonNode.path("error").asString(GENERIC_CONVERSION_ERROR)
                } catch (e: Exception) {
                    log.error(LogSanitizer.sanitize(e.message), LogSanitizer.sanitize(e))
                    GENERIC_CONVERSION_ERROR
                }
            }
            jobEntry.errorMessage = userMessage
            renderingJobRepository.save(jobEntry)
            playoutUrlSubJob.status = SubJobStatus.FAILED
            playoutUrlSubJob.finishedDate = Instant.now()
            playoutUrlSubJob.errorMessage = userMessage
            subJobRepository.save(playoutUrlSubJob)
        }
        mainJobLogic.processMainJob(message.id)
    }

    /**
     * The node's own http(s) link (`ccm:wwwurl`, kept as [RenderingJob.externalUrl]) for a free medium whose
     * mimetype the repository does not play out, or null when the SODIX playout link applies.
     */
    private fun nodeOwnLink(message: SodixJobMessage, jobEntry: RenderingJob): String? {
        if (message.isPaidMedia) return null
        val link = jobEntry.externalUrl?.let { HtmlUtils.htmlUnescape(it) }?.takeIf {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        } ?: return null
        return try {
            val module = moduleRegistry.getRenderModule<SodixRenderModule>(jobEntry.module)
            link.takeUnless { module.isPlayableMimetype(jobEntry.repoId, jobEntry.mimeType) }
        } catch (e: Exception) {
            log.warn("Could not check the Sodix playout mimetypes of job ${message.id}: ${LogSanitizer.sanitize(e.message)}")
            null
        }
    }
}
