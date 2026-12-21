package org.edu_sharing.rendering.modules.unitube

import org.edu_sharing.generated.repository.backend.services.rest.client.model.Node
import org.edu_sharing.rendering.core.dto.ObjectLink
import org.edu_sharing.rendering.core.dto.RenderDataResponse
import org.edu_sharing.rendering.core.exception.ObjectTypeNotSupportedException
import org.edu_sharing.rendering.edusharingRepo.services.RepositoryRegistrationStorageService
import org.edu_sharing.rendering.modules.ThirdPartyModule
import org.edu_sharing.rendering.modules.WwwUrlMatchingModule
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.util.HtmlUtils
import org.springframework.web.util.UriComponentsBuilder

/**
 * Optional module UNITUBE: a link node whose `ccm:wwwurl` contains the repository's configured needle is
 * answered synchronously with the URL to embed in an iframe (no job, no storage).
 *
 * Per-repository credentials: `needle` (required) and `portalUrl` (optional).
 */
@Component
class UniTubeRenderModule(
    private val repositoryRegistrationStorageService: RepositoryRegistrationStorageService
) : WwwUrlMatchingModule, ThirdPartyModule {

    private val log = LoggerFactory.getLogger(javaClass)

    companion object {
        const val MODULE_NAME = "UNITUBE"
        const val CREDENTIAL_NEEDLE = "needle"
        const val CREDENTIAL_PORTAL_URL = "portalUrl"
        private const val WWWURL_PROPERTY = "ccm:wwwurl"

        /**
         * Builds the URL to embed for a UniTube link.
         *
         * - If [url] contains `portal`, has a non-blank `id` query parameter and [portalUrl] is not blank, the
         *   result is [portalUrl] with its `id` query parameter set (replaced) to that id; other query
         *   parameters of [portalUrl] are kept.
         * - Otherwise [url] is returned unchanged (the legacy plugin produced `portalUrl?id=` for a missing id).
         *
         * The result must be an absolute `http`/`https` URL; anything else (`javascript:`, `ftp:`, relative, ...)
         * is rejected with [ObjectTypeNotSupportedException], which the user sees as the generic
         * "not supported" message.
         */
        fun toEmbedUrl(url: String, portalUrl: String?): String {
            val id = if (url.contains("portal") && !portalUrl.isNullOrBlank()) {
                runCatching { UriComponentsBuilder.fromUriString(url).build().queryParams.getFirst("id") }
                    .getOrNull()?.takeIf { it.isNotBlank() }
            } else null
            val embedUrl = if (id != null) {
                UriComponentsBuilder.fromUriString(portalUrl!!)
                    .replaceQueryParam("id", id)
                    .build()
                    .toUriString()
            } else {
                url
            }
            val scheme = runCatching { UriComponentsBuilder.fromUriString(embedUrl).build().scheme }.getOrNull()
            if (scheme == null || !(scheme.equals("http", true) || scheme.equals("https", true))) {
                throw ObjectTypeNotSupportedException("UniTube embed URL must be http(s)")
            }
            return embedUrl
        }
    }

    override fun module() = MODULE_NAME
    override fun isOptionalModule() = true
    override fun getNodePermissionExpirationTime(): Long? = null

    override fun wwwUrlNeedle(repoId: String): String? {
        val registration = repositoryRegistrationStorageService.getRegistrationByRepoId(repoId).orElse(null)
            ?: return null
        if (!registration.optionalModules.contains(MODULE_NAME)) return null
        return registration.module[MODULE_NAME]?.credentials?.get(CREDENTIAL_NEEDLE)?.takeIf { it.isNotBlank() }
    }

    override fun handle(node: Node): RenderDataResponse {
        val repoId = node.ref?.repo ?: throw ObjectTypeNotSupportedException()
        val needle = wwwUrlNeedle(repoId)
        val url = node.properties?.get(WWWURL_PROPERTY)?.firstOrNull()?.let { HtmlUtils.htmlUnescape(it) }
        if (needle.isNullOrBlank() || url.isNullOrBlank() || !url.contains(needle)) {
            throw ObjectTypeNotSupportedException()
        }
        val portalUrl = getCredentials(repoId).get(CREDENTIAL_PORTAL_URL)
        val embedUrl = toEmbedUrl(url, portalUrl)
        log.debug("UniTube node {} embeds {}", node.ref?.id, embedUrl)
        return RenderDataResponse(objectLinks = listOf(ObjectLink(link = embedUrl)), module = MODULE_NAME)
    }

    override fun validateThirdPartyCredentials(credentials: Map<String, String>, repoId: String) {
        validateCredentials(credentials, setOf(CREDENTIAL_NEEDLE), module())
        val portalUrl = credentials[CREDENTIAL_PORTAL_URL]
        if (!portalUrl.isNullOrBlank()) {
            val uri = runCatching { UriComponentsBuilder.fromUriString(portalUrl).build() }.getOrNull()
            val validScheme = uri?.scheme.equals("http", true) || uri?.scheme.equals("https", true)
            if (!validScheme || uri?.host.isNullOrBlank()) {
                throw IllegalArgumentException(
                    "Cannot register $MODULE_NAME service. The value of $CREDENTIAL_PORTAL_URL must be an absolute http(s) URL."
                )
            }
        }
    }

    override fun getCredentials(repoId: String): Map<String, String> {
        val registration = repositoryRegistrationStorageService.getRegistrationByRepoId(repoId)
            .orElseThrow { IllegalArgumentException("Unknown repository id: $repoId") }
        return registration.module[module()]?.credentials ?: mapOf()
    }
}
