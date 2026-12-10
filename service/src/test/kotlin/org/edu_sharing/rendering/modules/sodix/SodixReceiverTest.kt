package org.edu_sharing.rendering.modules.sodix

import com.rabbitmq.client.Channel
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.edu_sharing.rendering.core.ErrorStrings.GENERIC_CONVERSION_ERROR
import org.edu_sharing.rendering.modules.ModuleRegistry
import org.edu_sharing.rendering.modules.RenderModule
import org.edu_sharing.rendering.renderingJob.MainJobLogic
import org.edu_sharing.rendering.renderingJob.entity.RenderingJob
import org.edu_sharing.rendering.renderingJob.entity.SubJob
import org.edu_sharing.rendering.renderingJob.entity.SubJobStatus
import org.edu_sharing.rendering.renderingJob.queue.AsyncAckDispatcher
import org.edu_sharing.rendering.renderingJob.repository.RenderingJobRepository
import org.edu_sharing.rendering.renderingJob.repository.SubJobRepository
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.function.client.WebClientResponseException
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The link [SodixReceiver] stores (SODIX-0001056287): a free medium whose mimetype is not played out (e.g. text/html)
 * links to the node's own ccm:wwwurl, as in the legacy rendering service - whether SODIX answers or fails.
 */
class SodixReceiverTest {

    private companion object {
        const val SODIX_ERROR = "Failed to resolve webviewer type! Please check the API mimetype: text/html"
        const val WWW_URL = "https://example.org/page?a=1&b=2"
        const val PLAYOUT_URL = "https://playout.sodix.de/show/4KCXpy"
    }

    private val sodixService = mockk<SodixApiCallerService>()
    private val renderingJobRepository = mockk<RenderingJobRepository>()
    private val subJobRepository = mockk<SubJobRepository>()
    private val mainJobLogic = mockk<MainJobLogic>()
    private val moduleRegistry = mockk<ModuleRegistry>()
    private val asyncAckDispatcher = mockk<AsyncAckDispatcher>()
    private val module = mockk<SodixRenderModule>()

    private val underTest = SodixReceiver(
        sodixService, renderingJobRepository, subJobRepository, mainJobLogic, moduleRegistry, asyncAckDispatcher
    )

    init {
        every { asyncAckDispatcher.dispatch(any(), any(), any(), any()) } answers { arg<() -> Unit>(3).invoke() }
        every { renderingJobRepository.save(any()) } answers { firstArg<RenderingJob>() }
        every { subJobRepository.save(any()) } answers { firstArg<SubJob>() }
        every { mainJobLogic.processMainJob(any()) } returns true
        every { moduleRegistry.getRenderModule<RenderModule>("SODIX") } returns module
        every { module.isPlayableMimetype("repo", "video/mp4") } returns true
        every { module.isPlayableMimetype("repo", "text/html") } returns false
    }

    private fun givenJob(mimeType: String, externalUrl: String? = "https://example.org/page?a=1&amp;b=2"): SubJob {
        val job = RenderingJob(
            module = "SODIX", esObjectType = "file-html", esObjectId = "n1", repoId = "repo", esHash = "h",
            mimeType = mimeType, nodeVersion = "1.0", externalUrl = externalUrl
        )
        val subJob = SubJob(routingKey = "sodix", parent = job)
        job.subJobs.add(subJob)
        every { mainJobLogic.getMainJobEntry(job.id.toString()) } returns job
        return subJob
    }

    private fun givenSodixRefuses() {
        every { sodixService.getContentUrl(any(), any(), any()) } throws WebClientResponseException.create(
            502, "Bad Gateway", HttpHeaders.EMPTY, """{"error":"$SODIX_ERROR"}""".toByteArray(), Charsets.UTF_8
        )
    }

    private fun givenSodixAnswers(downloadUrl: String? = "https://dl/x") {
        every { sodixService.getContentUrl(any(), any(), any()) } returns Pair(PLAYOUT_URL, downloadUrl)
    }

    private fun receive(subJob: SubJob, isPaidMedia: Boolean = false) {
        val job = subJob.parent
        underTest.receiveMessage(
            SodixJobMessage(id = job.id.toString(), nodeId = "n1", identifier = "SODIX-1", isPaidMedia = isPaidMedia, role = ""),
            mockk<Channel>(), 1L, "sodix"
        )
    }

    @Test
    fun refusedMediumThatIsNotPlayedOutIsOfferedAsTheNodesLink() {
        val subJob = givenJob("text/html")
        givenSodixRefuses()

        receive(subJob)

        assertEquals(SubJobStatus.FINISHED, subJob.status)
        assertEquals(WWW_URL, subJob.message)
        assertNull(subJob.additionalData)
        assertNull(subJob.parent.errorMessage)
        verify { mainJobLogic.processMainJob(subJob.parent.id.toString()) }
    }

    /**
     * SODIX-0001056287 as the legacy rendering service shows it: a free text/html medium (mediatype file-script)
     * whose "to original page" button opens the node's own ccm:wwwurl. SODIX answers with a playout window, but its
     * player only shows "Failed to resolve webviewer type", so that window must not be offered.
     */
    @Test
    fun sodix0001056287OpensTheOriginalPageLikeTheLegacyService() {
        val subJob = givenJob("text/html", externalUrl = "https://becherklasse.staedelmuseum.de/")
        givenSodixAnswers(downloadUrl = null)

        receive(subJob)

        assertEquals(SubJobStatus.FINISHED, subJob.status)
        assertEquals("https://becherklasse.staedelmuseum.de/", subJob.message)
        assertNull(subJob.additionalData)
    }

    @Test
    fun servedMediumThatIsNotPlayedOutLinksToTheNodeAndKeepsTheDownload() {
        val subJob = givenJob("text/html")
        givenSodixAnswers()

        receive(subJob)

        assertEquals(SubJobStatus.FINISHED, subJob.status)
        assertEquals(WWW_URL, subJob.message)
        assertEquals(mapOf("downloadUrl" to "https://dl/x"), subJob.additionalData)
    }

    @Test
    fun servedPlayableMediumKeepsTheSodixLink() {
        val subJob = givenJob("video/mp4")
        givenSodixAnswers()

        receive(subJob)

        assertEquals(SubJobStatus.FINISHED, subJob.status)
        assertEquals(PLAYOUT_URL, subJob.message)
        assertEquals(mapOf("downloadUrl" to "https://dl/x"), subJob.additionalData)
    }

    @Test
    fun servedPaidMediumKeepsTheSodixLink() {
        val subJob = givenJob("text/html")
        givenSodixAnswers()

        receive(subJob, isPaidMedia = true)

        assertEquals(PLAYOUT_URL, subJob.message)
    }

    @Test
    fun refusedPlayableMediumStaysAFailure() {
        val subJob = givenJob("video/mp4")
        givenSodixRefuses()

        receive(subJob)

        assertEquals(SubJobStatus.FAILED, subJob.status)
        assertEquals(SODIX_ERROR, subJob.parent.errorMessage)
    }

    @Test
    fun refusedPaidMediumStaysAFailure() {
        val subJob = givenJob("text/html")
        givenSodixRefuses()

        receive(subJob, isPaidMedia = true)

        assertEquals(SubJobStatus.FAILED, subJob.status)
        assertEquals(SODIX_ERROR, subJob.parent.errorMessage)
    }

    @Test
    fun refusedMediumWithoutHttpLinkStaysAFailure() {
        val subJob = givenJob("text/html", externalUrl = "javascript:alert(1)")
        every { sodixService.getContentUrl(any(), any(), any()) } throws IllegalStateException("boom")

        receive(subJob)

        assertEquals(SubJobStatus.FAILED, subJob.status)
        assertEquals(GENERIC_CONVERSION_ERROR, subJob.parent.errorMessage)
    }
}
