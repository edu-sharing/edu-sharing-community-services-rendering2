package org.edu_sharing.rendering.modules.eduhtml

import org.edu_sharing.generated.repository.backend.services.rest.client.model.Node
import org.edu_sharing.rendering.core.dto.CacheObject
import org.edu_sharing.rendering.core.dto.ObjectLink
import org.edu_sharing.rendering.core.dto.mapper.Mapper
import org.edu_sharing.rendering.core.exception.ResourceNotFoundException
import org.edu_sharing.rendering.renderingJob.queue.JobMessagePublisher
import org.edu_sharing.rendering.renderingJob.entity.RenderingJobStatus
import org.edu_sharing.rendering.renderingJob.entity.SubJob
import org.edu_sharing.rendering.renderingJob.queue.RenderingJobMessage
import org.edu_sharing.rendering.renderingJob.repository.RenderingJobRepository
import org.edu_sharing.rendering.renderingJob.repository.SubJobRepository
import org.edu_sharing.rendering.renderingJob.retrieveOrCreateDeduplicatedJob
import org.edu_sharing.rendering.storage.StaticStorageService
import org.edu_sharing.rendering.utils.storageNodeId
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service

@Service
class EduHtmlService(
    private val mapper: Mapper,
    private val jobRepository: RenderingJobRepository,
    private val jobMessagePublisher: JobMessagePublisher,
    private val storageImplementation: StaticStorageService,
    private val subJobRepository: SubJobRepository
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Value($$"${app.queue.topicExchange}")
    lateinit var topicExchangeName: String

    @Value($$"${app.queue.edu-html.key}")
    lateinit var jobRoutingKey: String

    companion object {
        const val MAIN_ENTITY_PROPERTY = "ccm:ccressourcemainentity"
        const val MAIN_ENTITY_KEY = "mainEntity"
        const val RESOURCE_TYPE_PROPERTY = "ccm:ccressourcetype"
        const val RESOURCE_SUBTYPE_PROPERTY = "ccm:ccresourcesubtype"
        const val STORYLINE_SUBTYPE = "articulate storyline"
        const val STORYLINE_ENTRY = "story.html"

        /** Resource types that are rendered as eduhtml when the SCORM module is not activated. */
        val SCORM_RESOURCE_TYPES = listOf("ADL SCORM", "IMS Common Cartridge")

        /**
         * Zero-byte object written as the **last** step of a successful extraction. A rendering is
         * only considered cached once this marker exists, which guards against two states in which
         * the entry point alone is present but the archive is not usable: an extraction that failed
         * part-way through (its already-uploaded objects used to be served forever, because the
         * entry point is typically near the top of the archive), and one that is still running.
         */
        const val COMPLETION_MARKER_PATH = ".rendering-complete"
    }

    fun createJob(node: Node, module: String): String {
        log.debug("Creating EduHTML job for nodeId ${node.ref.id}, module $module")
        return retrieveOrCreateDeduplicatedJob(
            findActiveJobId = {
                findActiveJobId(node, module)?.also { log.debug("Reusing existing EduHTML job {} for nodeId {}", it, node.ref.id) }
            },
            create = { createNewJob(node, module) }
        )
    }

    private fun createNewJob(node: Node, module: String): String {
        var job = mapper.nodeToRenderingJob(
            node = node,
            module = module,
            isConversionType = true
        )
        // Participate in the activeJobPerNodeHash unique index (one active job per node+hash).
        job.deduplicated = true
        job = jobRepository.save(job)

        val subJob = SubJob(
            routingKey = jobRoutingKey,
            parent = job
        )
        resolveMainEntity(node)?.let { subJob.additionalData = mapOf(MAIN_ENTITY_KEY to it) }
        subJobRepository.save(subJob)

        val message = RenderingJobMessage(id = job.id.toString())
        log.debug("Sending EduHTML job message for jobId {} to queue {}", job.id, jobRoutingKey)
        jobMessagePublisher.publishForJob(topicExchangeName, jobRoutingKey, message, job.id)

        return job.id.toString()
    }

    // Only jobs of this module: after the SCORM module was (de)activated, an active job of the other module
    // for the same node must not be handed out as an eduhtml job.
    private fun findActiveJobId(node: Node, module: String): String? =
        jobRepository.findAllByEsObjectId(node.storageNodeId())
            .firstOrNull { it.status <= RenderingJobStatus.PROCESSING && it.module == module }
            ?.id?.toString()

    fun getObjectLink(cacheObject: CacheObject, candidates: List<String>): ObjectLink {
        log.debug("Looking up cached EduHTML entry point for nodeId {}, candidates {}", cacheObject.nodeId, candidates)
        if (!storageImplementation.objectExists(cacheObject, COMPLETION_MARKER_PATH)) {
            log.debug(
                "EduHTML rendering for nodeId {} has no completion marker, treating it as not cached",
                cacheObject.nodeId
            )
            throw ResourceNotFoundException("Resource ${cacheObject.nodeId} not cached")
        }
        val entryPath = candidates.firstOrNull { storageImplementation.objectExists(cacheObject, it) }
            ?: throw ResourceNotFoundException("Resource ${cacheObject.nodeId} not cached")

        return storageImplementation.getObjectLink(cacheObject, entryPath)
    }

    /**
     * Resolves the entry-point override as OLD `mod_html::getIndexFileName` did, or `null` if there is none:
     * a SCORM / Common Cartridge node with the subtype `articulate storyline` starts at `story.html`,
     * otherwise the node's [`ccm:ccressourcemainentity`] property applies. The exact property spellings
     * (double-s `ccressource`, single-s `ccresourcesubtype`) are intentional and must match the
     * repository's metadata.
     */
    fun resolveMainEntity(node: Node): String? {
        if (isStorylineScorm(node)) {
            return STORYLINE_ENTRY
        }
        return firstProperty(node, MAIN_ENTITY_PROPERTY)
            ?.takeIf { it.isNotBlank() }
            ?.trimStart('/')
    }

    private fun isStorylineScorm(node: Node): Boolean =
        firstProperty(node, RESOURCE_TYPE_PROPERTY) in SCORM_RESOURCE_TYPES &&
            firstProperty(node, RESOURCE_SUBTYPE_PROPERTY)?.lowercase() == STORYLINE_SUBTYPE

    private fun firstProperty(node: Node, property: String): String? =
        node.properties?.get(property)?.firstOrNull()

    /**
     * Prioritized list of archive-relative entry-point paths to look for: the custom override
     * if present, otherwise the conventional defaults including Articulate Storyline's `story.html`.
     */
    fun entryCandidates(mainEntity: String?): List<String> =
        mainEntity?.let { listOf(it) } ?: listOf("index.html", "index.htm", "story.html")
}
