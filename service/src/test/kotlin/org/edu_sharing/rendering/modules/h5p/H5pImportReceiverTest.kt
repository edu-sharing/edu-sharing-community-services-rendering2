package org.edu_sharing.rendering.modules.h5p

import io.mockk.*
import org.edu_sharing.rendering.config.AppInfo
import org.edu_sharing.rendering.config.H5P_BASE_PATH
import org.edu_sharing.rendering.core.dto.CacheObject
import org.edu_sharing.rendering.core.dto.mapper.Mapper
import org.edu_sharing.rendering.renderingJob.MainJobLogic
import org.edu_sharing.rendering.renderingJob.SubJobHeartbeat
import org.edu_sharing.rendering.renderingJob.entity.RenderingJob
import org.edu_sharing.rendering.renderingJob.entity.RenderingJobStatus
import org.edu_sharing.rendering.renderingJob.entity.SubJob
import org.edu_sharing.rendering.renderingJob.entity.SubJobStatus
import org.edu_sharing.rendering.renderingJob.queue.RenderingJobMessage
import org.edu_sharing.rendering.renderingJob.repository.RenderingJobRepository
import org.edu_sharing.rendering.renderingJob.repository.SubJobRepository
import org.edu_sharing.rendering.testUtils.JobDataProvider
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.http.HttpHeaders
import org.edu_sharing.rendering.core.ErrorStrings


class H5pImportReceiverTest {

    // Create mocks
    private val mainJobLogic = mockk<MainJobLogic>()
    private val renderingJobRepository = mockk<RenderingJobRepository>()
    private val subJobRepository = mockk<SubJobRepository>()
    private val h5pUploadService = mockk<H5pUploadService>()
    private val jobDataProvider = JobDataProvider()
    private val mapper = Mapper()
    private val appInfo = AppInfo()
    // Real instance (not a mock): run() just executes the block synchronously, and the periodic
    // touch (every 5 min) never fires within a unit test's lifetime, so no stubbing needed.
    private val subJobHeartbeat = SubJobHeartbeat(mockk(relaxed = true))

    // The class under test
    private val underTest = H5pImportReceiver(
        mainJobLogic,
        renderingJobRepository,
        subJobRepository,
        h5pUploadService,
        mapper,
        appInfo,
        subJobHeartbeat
    )

    @BeforeEach
    fun setUp() {
        appInfo.public = AppInfo.ConnectionInfo("http", "localhost", 80, "", "http://localhost:80", )
    }

    @Test
    fun testReceiveMessageSetsSubJobToFinishedIfUploadSucceeds() {

        // Arrange
        val message = RenderingJobMessage("messageId")
        val job = jobDataProvider.getJobWithoutSubJobs("H5P")
        val subJob = jobDataProvider.getDummySubJob(
            subId = JobDataProvider.SUB_ID_1,
            mimeType = "application/zip",
            module = "H5P",
            quality = 0,
            status = SubJobStatus.QUEUED
        )
        job.subJobs.add(subJob)

        val subJobSlot = slot<SubJob>()
        val mainJobSlot = slot<RenderingJob>()
        val statusList = mutableListOf<SubJobStatus>()
        val cacheObjectSlot = slot<CacheObject>()

        every { mainJobLogic.getMainJobEntry(message.id) } returns job
        every { renderingJobRepository.save(capture(mainJobSlot)) } answers {
            Assertions.assertEquals(RenderingJobStatus.PROCESSING, mainJobSlot.captured.status)
            job
        }
        every { subJobRepository.save(capture(subJobSlot)) } answers {
            statusList.add(subJobSlot.captured.status)
            subJob
        }
        every { h5pUploadService.getContentId(capture(cacheObjectSlot)) } answers {
            Assertions.assertEquals(JobDataProvider.ES_OBJECT_ID, cacheObjectSlot.captured.nodeId)
            Assertions.assertEquals(JobDataProvider.HASH, cacheObjectSlot.captured.hash)
            "contentId"
        }
        every { mainJobLogic.processMainJob(message.id) } returns true

        // Act
        underTest.receiveMessage(message)

        // Assert
        val expectedStatusSequence = mutableListOf(SubJobStatus.PROCESSING, SubJobStatus.FINISHED)
        assert(statusList == expectedStatusSequence)

        assert(subJob.message == "http://localhost:80$H5P_BASE_PATH/contentId")

        verify(exactly = 1) { mainJobLogic.getMainJobEntry(message.id) }
        verify(exactly = 1) { renderingJobRepository.save(any()) }

        verify(exactly = 2) { subJobRepository.save(any()) }

        verify(exactly = 1) { h5pUploadService.getContentId(any()) }
        verify(exactly = 1) { mainJobLogic.processMainJob(any()) }
        confirmVerified(mainJobLogic, renderingJobRepository, subJobRepository, h5pUploadService)
    }

    @Test
    fun testReceiveMessageJustReturnsIfNoMainJobFound() {
        // Arrange
        val message = RenderingJobMessage("messageId")
        every { mainJobLogic.getMainJobEntry(message.id) } returns null

        // Act
        underTest.receiveMessage(message)

        // Assert
        verify(exactly = 1) { mainJobLogic.getMainJobEntry(message.id) }
        confirmVerified(mainJobLogic)
    }


    @Test
    fun testReceiveMessageJustReturnsIfMainJobHasNoSubJobs() {
        // Arrange
        val message = RenderingJobMessage("messageId")
        val mainJob = jobDataProvider.getJobWithoutSubJobs("H5P")
        every { mainJobLogic.getMainJobEntry(message.id) } returns mainJob

        // Act
        underTest.receiveMessage(message)

        // Assert
        verify(exactly = 1) { mainJobLogic.getMainJobEntry(message.id) }
        confirmVerified(mainJobLogic)
    }

    @Test
    fun testReceiveMessageJustReturnsIfSubJobIsNotQueued() {
        // A redelivered message must not import a second time — the sub-job is the stage marker.
        // Arrange
        val message = RenderingJobMessage("messageId")
        val job = jobDataProvider.getJobWithoutSubJobs("H5P")
        job.subJobs.add(
            jobDataProvider.getDummySubJob(
                subId = JobDataProvider.SUB_ID_1,
                mimeType = "application/zip",
                module = "H5P",
                quality = 0,
                status = SubJobStatus.PROCESSING
            )
        )
        every { mainJobLogic.getMainJobEntry(message.id) } returns job

        // Act
        underTest.receiveMessage(message)

        // Assert
        verify(exactly = 1) { mainJobLogic.getMainJobEntry(message.id) }
        confirmVerified(mainJobLogic, renderingJobRepository, subJobRepository, h5pUploadService)
    }

    @Test
    fun testReceiveMessageSetsSubJobToFailedIfUploadFails() {
        // Arrange
        val message = RenderingJobMessage("messageId")
        val job = jobDataProvider.getJobWithoutSubJobs("H5P")
        val subJob = jobDataProvider.getDummySubJob(
            subId = JobDataProvider.SUB_ID_1,
            mimeType = "application/zip",
            module = "H5P",
            quality = 0,
            status = SubJobStatus.QUEUED
        )
        job.subJobs.add(subJob)

        val subJobSlot = slot<SubJob>()
        val mainJobSlot = slot<RenderingJob>()
        val statusList = mutableListOf<SubJobStatus>()
        val cacheObjectSlot = slot<CacheObject>()
        val testMessage = "testMessage"

        every { mainJobLogic.getMainJobEntry(message.id) } returns job
        every { renderingJobRepository.save(capture(mainJobSlot)) } answers {
            Assertions.assertEquals(RenderingJobStatus.PROCESSING, mainJobSlot.captured.status)
            job
        }
        every { subJobRepository.save(capture(subJobSlot)) } answers {
            statusList.add(subJobSlot.captured.status)
            subJob
        }
        every { h5pUploadService.getContentId(capture(cacheObjectSlot)) } answers {
            Assertions.assertEquals(JobDataProvider.ES_OBJECT_ID, cacheObjectSlot.captured.nodeId)
            Assertions.assertEquals(JobDataProvider.HASH, cacheObjectSlot.captured.hash)
            throw Exception(testMessage)
        }
        every { mainJobLogic.processMainJob(message.id) } returns true
        justRun { renderingJobRepository.updateErrorMessageWithoutVersion(any(), any()) }

        // Act
        underTest.receiveMessage(message)

        // Assert
        val expectedStatusSequence = mutableListOf(SubJobStatus.PROCESSING, SubJobStatus.FAILED)
        assert(statusList == expectedStatusSequence)

        verify(exactly = 1) { mainJobLogic.getMainJobEntry(message.id) }
        // saved once, for PROCESSING; the message the client shows is set without a second save (see below)
        verify(exactly = 1) { renderingJobRepository.save(any()) }
        verify(exactly = 1) {
            renderingJobRepository.updateErrorMessageWithoutVersion(job.id, ErrorStrings.GENERIC_CONVERSION_ERROR)
        }
        assertEquals(ErrorStrings.GENERIC_CONVERSION_ERROR, subJob.errorMessage)

        verify(exactly = 2) { subJobRepository.save(any()) }

        verify(exactly = 1) { h5pUploadService.getContentId(any()) }
        verify(exactly = 1) { mainJobLogic.processMainJob(any()) }
        confirmVerified(mainJobLogic, renderingJobRepository, subJobRepository, h5pUploadService)
    }

    /**
     * What the user is told when lumi refuses the package. The client shows the *main* job's message - a failed
     * sub-job is left out of the job info - so it has to be set there, not only on the sub-job.
     */
    private fun runImportThatFailsWith(failure: Throwable): Pair<RenderingJob, SubJob> {
        val message = RenderingJobMessage("messageId")
        val job = jobDataProvider.getJobWithoutSubJobs("H5P")
        val subJob = jobDataProvider.getDummySubJob(
            subId = JobDataProvider.SUB_ID_1, mimeType = "application/zip", module = "H5P", quality = 0,
            status = SubJobStatus.QUEUED
        )
        job.subJobs.add(subJob)
        every { mainJobLogic.getMainJobEntry(message.id) } returns job
        every { renderingJobRepository.save(any()) } answers { firstArg() }
        every { subJobRepository.save(any()) } answers { firstArg() }
        every { h5pUploadService.getContentId(any()) } throws failure
        every { mainJobLogic.processMainJob(message.id) } returns true
        justRun { renderingJobRepository.updateErrorMessageWithoutVersion(any(), any()) }

        underTest.receiveMessage(message)

        return job to subJob
    }

    /** The message the client is going to see for [job]: what was written to the main job. */
    private fun messageSetOn(job: RenderingJob): String {
        val message = slot<String>()
        verify(exactly = 1) { renderingJobRepository.updateErrorMessageWithoutVersion(job.id, capture(message)) }
        return message.captured
    }

    private fun lumiAnswered(status: Int) =
        WebClientResponseException.create(status, "status $status", HttpHeaders.EMPTY, "lumi says no".toByteArray(), null)

    @Test
    fun testAPackageThatIsTooLargeReachesTheClientThroughTheMainJob() {
        val (job, subJob) = runImportThatFailsWith(lumiAnswered(413))

        assertEquals(ErrorStrings.H5P_PACKAGE_TOO_LARGE, messageSetOn(job))
        assertEquals(ErrorStrings.H5P_PACKAGE_TOO_LARGE, subJob.errorMessage)
        assertEquals("lumi says no", subJob.errorDetail)
        assertEquals(SubJobStatus.FAILED, subJob.status)
    }

    @Test
    fun testAnInvalidPackageIsReportedAsInvalid() {
        for (status in listOf(400, 422)) {
            val (job, subJob) = runImportThatFailsWith(lumiAnswered(status))

            assertEquals(ErrorStrings.H5P_PACKAGE_INVALID, subJob.errorMessage, "status $status")
            assertEquals(ErrorStrings.H5P_PACKAGE_INVALID, messageSetOn(job), "status $status")
            clearMocks(renderingJobRepository, answers = false)
        }
    }

    @Test
    fun testAnOperationalFailureOfLumiGetsTheGenericMessageOnTheMainJobToo() {
        // Without it the client got no message at all and had to make one up.
        val (job, subJob) = runImportThatFailsWith(lumiAnswered(503))

        assertEquals(ErrorStrings.GENERIC_CONVERSION_ERROR, messageSetOn(job))
        assertEquals(ErrorStrings.GENERIC_CONVERSION_ERROR, subJob.errorMessage)
    }

    @Test
    fun testAFailureToSetTheMessageNeverKeepsTheJobFromEnding() {
        // This is what left the sub-job in PROCESSING for good: an exception here escaped the listener, so the
        // sub-job was never saved as FAILED and the job never aggregated.
        val message = RenderingJobMessage("messageId")
        val job = jobDataProvider.getJobWithoutSubJobs("H5P")
        val subJob = jobDataProvider.getDummySubJob(
            subId = JobDataProvider.SUB_ID_1, mimeType = "application/zip", module = "H5P", quality = 0,
            status = SubJobStatus.QUEUED
        )
        job.subJobs.add(subJob)
        every { mainJobLogic.getMainJobEntry(message.id) } returns job
        every { renderingJobRepository.save(any()) } answers { firstArg() }
        every { subJobRepository.save(any()) } answers { firstArg() }
        every { h5pUploadService.getContentId(any()) } throws lumiAnswered(413)
        every { renderingJobRepository.updateErrorMessageWithoutVersion(any(), any()) } throws
            RuntimeException("mongo down")
        every { mainJobLogic.processMainJob(message.id) } returns true

        underTest.receiveMessage(message)

        assertEquals(SubJobStatus.FAILED, subJob.status)
        verify(exactly = 2) { subJobRepository.save(any()) }
        verify(exactly = 1) { mainJobLogic.processMainJob(message.id) }
    }

    @Test
    fun testASuccessfulImportLeavesTheMainJobWithoutAnErrorMessage() {
        val message = RenderingJobMessage("messageId")
        val job = jobDataProvider.getJobWithoutSubJobs("H5P")
        job.subJobs.add(
            jobDataProvider.getDummySubJob(
                subId = JobDataProvider.SUB_ID_1, mimeType = "application/zip", module = "H5P", quality = 0,
                status = SubJobStatus.QUEUED
            )
        )
        every { mainJobLogic.getMainJobEntry(message.id) } returns job
        every { renderingJobRepository.save(any()) } answers { firstArg() }
        every { subJobRepository.save(any()) } answers { firstArg() }
        every { h5pUploadService.getContentId(any()) } returns "contentId"
        every { mainJobLogic.processMainJob(message.id) } returns true

        underTest.receiveMessage(message)

        Assertions.assertNull(job.errorMessage)
        verify(exactly = 1) { renderingJobRepository.save(any()) }
        verify(exactly = 0) { renderingJobRepository.updateErrorMessageWithoutVersion(any(), any()) }
    }

    /**
     * Runs an import whose outcome cannot be saved: the second save of the sub-job (the outcome; the first is
     * PROCESSING) fails like it did when the heartbeat had moved the version on during a long upload.
     */
    private fun runImportWhoseOutcomeCannotBeSaved(upload: () -> String): Pair<RenderingJob, SubJob> {
        val message = RenderingJobMessage("messageId")
        val job = jobDataProvider.getJobWithoutSubJobs("H5P")
        val subJob = jobDataProvider.getDummySubJob(
            subId = JobDataProvider.SUB_ID_1, mimeType = "application/zip", module = "H5P", quality = 0,
            status = SubJobStatus.QUEUED
        )
        job.subJobs.add(subJob)
        every { mainJobLogic.getMainJobEntry(message.id) } returns job
        every { renderingJobRepository.save(any()) } answers { firstArg() }
        every { subJobRepository.save(any()) } answers { firstArg() } andThenThrows
            OptimisticLockingFailureException("Cannot save entity with version 4 to collection subJob")
        every { h5pUploadService.getContentId(any()) } answers { upload() }
        justRun { renderingJobRepository.updateErrorMessageWithoutVersion(any(), any()) }
        justRun { subJobRepository.updateStatusWithoutVersion(any(), any()) }
        every { mainJobLogic.processMainJob(message.id) } returns true

        underTest.receiveMessage(message)

        return job to subJob
    }

    @Test
    fun testASuccessfulImportWhoseOutcomeCannotBeSavedFailsTheJobInsteadOfLeavingItProcessing() {
        // The sub-job stayed PROCESSING and the client showed a spinner, also after a reload.
        val (job, subJob) = runImportWhoseOutcomeCannotBeSaved { "contentId" }

        verify(exactly = 1) { subJobRepository.updateStatusWithoutVersion(subJob.id, SubJobStatus.FAILED) }
        assertEquals(ErrorStrings.GENERIC_CONVERSION_ERROR, messageSetOn(job))
        verify(exactly = 1) { mainJobLogic.processMainJob("messageId") }
    }

    @Test
    fun testAFailedImportWhoseOutcomeCannotBeSavedKeepsItsOwnMessage() {
        val (job, subJob) = runImportWhoseOutcomeCannotBeSaved { throw lumiAnswered(413) }

        verify(exactly = 1) { subJobRepository.updateStatusWithoutVersion(subJob.id, SubJobStatus.FAILED) }
        assertEquals(ErrorStrings.H5P_PACKAGE_TOO_LARGE, messageSetOn(job))
        verify(exactly = 1) { mainJobLogic.processMainJob("messageId") }
    }

    @Test
    fun testAJobWhoseOutcomeCannotBeSavedNorFailedStillGetsAggregated() {
        // Mongo is gone altogether: nothing to do but log - the stale-job reaper times the sub-job out.
        every { subJobRepository.updateStatusWithoutVersion(any(), any()) } throws RuntimeException("mongo down")
        every { renderingJobRepository.updateErrorMessageWithoutVersion(any(), any()) } throws RuntimeException("mongo down")
        val message = RenderingJobMessage("messageId")
        val job = jobDataProvider.getJobWithoutSubJobs("H5P")
        job.subJobs.add(
            jobDataProvider.getDummySubJob(
                subId = JobDataProvider.SUB_ID_1, mimeType = "application/zip", module = "H5P", quality = 0,
                status = SubJobStatus.QUEUED
            )
        )
        every { mainJobLogic.getMainJobEntry(message.id) } returns job
        every { renderingJobRepository.save(any()) } answers { firstArg() }
        every { subJobRepository.save(any()) } answers { firstArg() } andThenThrows RuntimeException("mongo down")
        every { h5pUploadService.getContentId(any()) } returns "contentId"
        every { mainJobLogic.processMainJob(message.id) } returns true

        underTest.receiveMessage(message)

        verify(exactly = 1) { mainJobLogic.processMainJob(message.id) }
    }
}
