package org.edu_sharing.rendering.modules.sodix

import org.edu_sharing.generated.repository.backend.services.rest.client.model.Node
import org.edu_sharing.rendering.core.dto.ObjectLink
import org.edu_sharing.rendering.core.dto.RenderDataResponse
import org.edu_sharing.rendering.core.exception.ObjectTypeNotSupportedException
import org.edu_sharing.rendering.core.dto.mapper.Mapper
import org.edu_sharing.rendering.edusharingRepo.services.RepositoryRegistrationStorageService
import org.edu_sharing.rendering.modules.RenderModule
import org.edu_sharing.rendering.modules.ThirdPartyModule
import org.edu_sharing.rendering.renderingJob.queue.JobMessagePublisher
import org.edu_sharing.rendering.renderingJob.entity.RenderingJob
import org.edu_sharing.rendering.renderingJob.entity.SubJob
import org.edu_sharing.rendering.renderingJob.repository.RenderingJobRepository
import org.edu_sharing.rendering.renderingJob.repository.SubJobRepository
import org.edu_sharing.rendering.utils.SecurityContextUtils
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.web.util.HtmlUtils
import java.util.regex.PatternSyntaxException

@Component
class SodixRenderModule(
    private val repositoryRegistrationStorageService: RepositoryRegistrationStorageService,
    private val mapper: Mapper,
    private val jobRepository: RenderingJobRepository,
    private val jobMessagePublisher: JobMessagePublisher,
    private val subJobRepository: SubJobRepository,
    @param:Value($$"${app.queue.topicExchange}")
    private val topicExchangeName: String,
    @param:Value($$"${app.queue.sodix.key}")
    private val jobRoutingKey: String
) : RenderModule, ThirdPartyModule {

    private val log = LoggerFactory.getLogger(javaClass)

    companion object {
        private val requiredCredentialKeys = setOf("baseurl")
        private val optionalCredentialKeys = setOf("playoutMimetypes", "allowExternalFrameSrc")
        private const val CREDENTIAL_PLAYOUT_MIMETYPES = "playoutMimetypes"
    }

    override fun getNodePermissionExpirationTime() = null

    override fun module() = "SODIX"
    override fun isOptionalModule() = true

    override fun handle(node: Node): RenderDataResponse {
        val isPaidMedia = node.properties?.getOrDefault("ccm:editorial_state", mutableListOf(""))[0] == "restricted_mz"
        // As the legacy plugin did: a free medium whose mimetype the repository does not play out (e.g. a link to a
        // web page, text/html) is not asked for a playout window at all - SODIX rejects it ("Failed to resolve
        // webviewer type") - but shown as a link to the node's own ccm:wwwurl. Paid media skip this check.
        if (!isPaidMedia && !isPlayoutMimetype(node)) {
            return linkResponse(node)
        }
        log.debug("Handling Sodix node ${node.ref.id}, creating async job")
        val replicationSource = node.properties?.getOrDefault("ccm:replicationsource", mutableListOf(""))[0]
        val replicationSourceId = node.properties?.getOrDefault("ccm:replicationsourceid", mutableListOf(""))[0]
        if (replicationSource.isNullOrBlank() || replicationSourceId.isNullOrBlank()) {
            log.error("Missing replication source data in request. Node: " + node.ref.id)
            throw IllegalArgumentException()
        }
        val job = mapper.nodeToRenderingJob(
            node = node,
            module = module(),
            isConversionType = true
        )
        jobRepository.save(job)

        subJobRepository.save(SubJob(
            routingKey = jobRoutingKey,
            parent = job
        ))

        var role = ""
        if (isPaidMedia) {
            role = SecurityContextUtils.currentUser().primaryAffiliation
        }
        val message = SodixJobMessage(
            id = job.id.toString(),
            nodeId = job.esObjectId,
            identifier = replicationSourceId,
            isPaidMedia = isPaidMedia,
            role = role
        )
        log.debug("Sending Sodix job message for jobId ${job.id}, identifier $replicationSourceId, isPaidMedia $isPaidMedia to queue $jobRoutingKey")
        jobMessagePublisher.publishForJob(topicExchangeName, jobRoutingKey, message, job.id)

        return RenderDataResponse(
            jobId = job.id.toString(),
            module = module()
        )
    }

    /**
     * Whether the node's mimetype matches the repository's `playoutMimetypes` pattern; true when none is configured.
     * An invalid pattern does not block the playout (the frontend applies the same pattern once more).
     */
    private fun isPlayoutMimetype(node: Node): Boolean {
        val pattern = getCredentials(node.ref.repo)[CREDENTIAL_PLAYOUT_MIMETYPES]?.takeIf { it.isNotBlank() } ?: return true
        val mimetype = node.mimetype ?: ""
        return try {
            Regex(pattern).containsMatchIn(mimetype)
        } catch (e: PatternSyntaxException) {
            log.warn("Invalid Sodix $CREDENTIAL_PLAYOUT_MIMETYPES pattern for repository ${node.ref.repo}: ${e.description}")
            true
        }
    }

    /**
     * Answers without a job: the frontend's SODIX view shows a link card for a link that is not a SODIX playout
     * window (no `additionalData` is sent, so `allowExternalFrameSrc` does not apply).
     */
    private fun linkResponse(node: Node): RenderDataResponse {
        val url = node.properties?.get("ccm:wwwurl")?.firstOrNull()?.let { HtmlUtils.htmlUnescape(it) }
        if (url.isNullOrBlank()) {
            log.debug("Sodix node ${node.ref.id} with mimetype ${node.mimetype} is not played out and has no ccm:wwwurl")
            throw ObjectTypeNotSupportedException()
        }
        log.debug("Sodix node ${node.ref.id} with mimetype ${node.mimetype} is not played out, rendering it as a link")
        return RenderDataResponse(objectLinks = listOf(ObjectLink(link = url)), module = module())
    }

    override fun validateThirdPartyCredentials(
        credentials: Map<String, String>,
        repoId: String
    ) {
        validateCredentials(
            credentials = credentials,
            requiredCredentialKeys = requiredCredentialKeys.filterNot { optionalCredentialKeys.contains(it) }.toSet(),
            moduleName = module()
        )
    }

    override fun getCredentials(repoId: String): Map<String, String> {
        val registration = repositoryRegistrationStorageService.getRegistrationByRepoId(repoId)
            .orElseThrow { IllegalArgumentException("Unknown repository id: $repoId") }
        return registration.module[module()]?.credentials ?: mapOf()
    }

    override fun getObjectLinkFromJobData(subJob: SubJob, renderingJob: RenderingJob): ObjectLink? {
        return subJob.message?.let { ObjectLink(link = it) }
    }

    override fun getAdditionalData(subJob: SubJob, repoId: String): Map<String, String>? {
        val clientSettings = getCredentials(repoId).filter { optionalCredentialKeys.contains(it.key) }
        val subJobAdditionalData = subJob.additionalData ?: emptyMap()

        return clientSettings + subJobAdditionalData
    }
}
