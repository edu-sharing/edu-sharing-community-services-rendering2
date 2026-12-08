package org.edu_sharing.rendering.modules.unitube

import io.mockk.every
import io.mockk.mockk
import org.edu_sharing.generated.repository.backend.services.rest.client.model.Node
import org.edu_sharing.generated.repository.backend.services.rest.client.model.NodeRef
import org.edu_sharing.rendering.core.exception.ObjectTypeNotSupportedException
import org.edu_sharing.rendering.edusharingRepo.entity.ModuleSettings
import org.edu_sharing.rendering.edusharingRepo.entity.RepositoryRegistration
import org.edu_sharing.rendering.edusharingRepo.services.RepositoryRegistrationStorageService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Optional
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UniTubeRenderModuleTest {

    private val storage = mockk<RepositoryRegistrationStorageService>()
    private val underTest = UniTubeRenderModule(storage)

    private fun registration(
        activated: Boolean = true,
        credentials: Map<String, String>? = mapOf("needle" to "unitube.example.org", "portalUrl" to "https://unitube.example.org/paella/ui/watch.html")
    ) = RepositoryRegistration(
        repoId = "home", url = "http://repo", publicKey = "k",
        optionalModules = if (activated) mutableListOf("UNITUBE") else mutableListOf(),
        module = if (credentials != null) mutableMapOf("UNITUBE" to ModuleSettings(credentials = credentials)) else mutableMapOf()
    )

    private fun givenRegistration(r: RepositoryRegistration) {
        every { storage.getRegistrationByRepoId("home") } returns Optional.of(r)
    }

    private fun node(url: String?, repo: String? = "home"): Node {
        val props = mutableMapOf<String, MutableList<String>>()
        url?.let { props["ccm:wwwurl"] = mutableListOf(it) }
        return Node().ref(NodeRef().id("n1").also { r -> repo?.let { r.repo(it) } }).properties(props)
    }

    // toEmbedUrl

    @Test
    fun portalUrlWithIdIsRewritten() {
        assertEquals(
            "https://unitube.example.org/paella/ui/watch.html?id=abc-123",
            UniTubeRenderModule.toEmbedUrl("https://unitube.example.org/portal/foo?x=1&id=abc-123", "https://unitube.example.org/paella/ui/watch.html")
        )
    }

    @Test
    fun portalUrlWithoutIdIsReturnedUnchanged() {
        val url = "https://unitube.example.org/portal/foo"
        assertEquals(url, UniTubeRenderModule.toEmbedUrl(url, "https://unitube.example.org/paella/ui/watch.html"))
    }

    @Test
    fun nonPortalUrlIsReturnedUnchanged() {
        val url = "https://unitube.example.org/paella/ui/watch.html?id=1"
        assertEquals(url, UniTubeRenderModule.toEmbedUrl(url, "https://other.example.org/watch.html"))
    }

    @Test
    fun withoutPortalUrlTheUrlIsReturnedUnchanged() {
        val url = "https://unitube.example.org/portal/foo?id=1"
        assertEquals(url, UniTubeRenderModule.toEmbedUrl(url, null))
        assertEquals(url, UniTubeRenderModule.toEmbedUrl(url, " "))
    }

    @Test
    fun portalUrlWithExistingQueryKeepsItAndReplacesId() {
        assertEquals(
            "https://u.example.org/watch.html?lang=de&id=9",
            UniTubeRenderModule.toEmbedUrl("https://u.example.org/portal?id=9", "https://u.example.org/watch.html?lang=de&id=old")
        )
    }

    @Test
    fun javascriptSchemeIsRejected() {
        assertThrows<ObjectTypeNotSupportedException> { UniTubeRenderModule.toEmbedUrl("javascript:alert(1)", null) }
    }

    @Test
    fun ftpAndRelativeAreRejected() {
        assertThrows<ObjectTypeNotSupportedException> { UniTubeRenderModule.toEmbedUrl("ftp://x/portal?id=1", null) }
        assertThrows<ObjectTypeNotSupportedException> { UniTubeRenderModule.toEmbedUrl("/portal?id=1", null) }
    }

    // handle

    @Test
    fun handleReturnsEmbedLinkSynchronously() {
        givenRegistration(registration())
        val response = underTest.handle(node("https://unitube.example.org/portal/x?a=1&amp;id=vid42"))
        assertEquals("UNITUBE", response.module)
        assertNull(response.jobId)
        assertEquals(
            listOf("https://unitube.example.org/paella/ui/watch.html?id=vid42"),
            response.objectLinks?.map { it.link }
        )
    }

    @Test
    fun handleThrowsWhenNeedleDoesNotMatch() {
        givenRegistration(registration())
        assertThrows<ObjectTypeNotSupportedException> { underTest.handle(node("https://youtube.com/watch?v=1")) }
    }

    @Test
    fun handleThrowsWithoutUrlOrRepo() {
        givenRegistration(registration())
        assertThrows<ObjectTypeNotSupportedException> { underTest.handle(node(null)) }
        assertThrows<ObjectTypeNotSupportedException> { underTest.handle(node("https://unitube.example.org/x", repo = null)) }
    }

    @Test
    fun handleRejectsNonHttpSchemeContainingNeedle() {
        givenRegistration(registration())
        assertThrows<ObjectTypeNotSupportedException> { underTest.handle(node("javascript:alert('unitube.example.org')")) }
        assertThrows<ObjectTypeNotSupportedException> { underTest.handle(node("ftp://unitube.example.org/video")) }
    }

    // wwwUrlNeedle

    @Test
    fun needleIsReturnedWhenActivated() {
        givenRegistration(registration())
        assertEquals("unitube.example.org", underTest.wwwUrlNeedle("home"))
    }

    @Test
    fun needleIsNullWhenNotActivatedBlankOrUnknown() {
        givenRegistration(registration(activated = false))
        assertNull(underTest.wwwUrlNeedle("home"))
        givenRegistration(registration(credentials = mapOf("needle" to "  ")))
        assertNull(underTest.wwwUrlNeedle("home"))
        givenRegistration(registration(credentials = null))
        assertNull(underTest.wwwUrlNeedle("home"))
        every { storage.getRegistrationByRepoId("nope") } returns Optional.empty()
        assertNull(underTest.wwwUrlNeedle("nope"))
    }

    // credentials

    @Test
    fun missingOrBlankNeedleIsRejected() {
        assertThrows<IllegalArgumentException> { underTest.validateThirdPartyCredentials(mapOf(), "home") }
        assertThrows<IllegalArgumentException> { underTest.validateThirdPartyCredentials(mapOf("needle" to ""), "home") }
    }

    @Test
    fun invalidPortalUrlIsRejected() {
        assertThrows<IllegalArgumentException> {
            underTest.validateThirdPartyCredentials(mapOf("needle" to "n", "portalUrl" to "javascript:alert(1)"), "home")
        }
        assertThrows<IllegalArgumentException> {
            underTest.validateThirdPartyCredentials(mapOf("needle" to "n", "portalUrl" to "/relative"), "home")
        }
    }

    @Test
    fun validCredentialsAreAccepted() {
        underTest.validateThirdPartyCredentials(mapOf("needle" to "n"), "home")
        underTest.validateThirdPartyCredentials(mapOf("needle" to "n", "portalUrl" to "https://a.example.org/w.html"), "home")
    }
}
