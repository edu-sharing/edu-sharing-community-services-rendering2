package org.edu_sharing.rendering.modules.h5p

import org.edu_sharing.rendering.core.ErrorStrings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.function.client.WebClientResponseException
import java.util.concurrent.TimeoutException

class H5pImportFailureTest {

    private fun lumiAnswered(status: Int, body: String = "") =
        WebClientResponseException.create(status, "status $status", HttpHeaders.EMPTY, body.toByteArray(), null)

    @Test
    fun `a package over a size limit is reported as too large`() {
        val failure = H5pImportFailure.of(
            lumiAnswered(413, "package-validation-failed:total-size-too-large (max: 1 GB, used: 1.38 GB)")
        )

        assertEquals(ErrorStrings.H5P_PACKAGE_TOO_LARGE, failure.userMessage)
        assertTrue(failure.packageProblem)
        assertEquals(413, failure.status)
        assertEquals("package-validation-failed:total-size-too-large (max: 1 GB, used: 1.38 GB)", failure.detail)
    }

    @Test
    fun `a package lumi rejects as invalid is reported as invalid`() {
        for (status in listOf(400, 422)) {
            val failure = H5pImportFailure.of(lumiAnswered(status, "not-in-whitelist"))

            assertEquals(ErrorStrings.H5P_PACKAGE_INVALID, failure.userMessage, "status $status")
            assertTrue(failure.packageProblem, "status $status")
        }
    }

    private fun body(errorId: String, vararg findings: Pair<String, String>) =
        """{"message": "msg", "errorId": "$errorId", "unknown": 1, "findings": [${
            findings.joinToString { (id, replacements) -> """{"errorId": "$id", "replacements": $replacements}""" }
        }]}"""

    private val missingLibrary = "missing-required-library" to """{"library": "H5P.InteractiveVideo-1.26"}"""
    private val notInWhitelist = "not-in-whitelist" to """{"filename": "content/images/a.svg"}"""

    private fun messageFor(body: String) = H5pImportFailure.of(lumiAnswered(422, body)).userMessage

    @Test
    fun `the findings of lumi choose the message`() {
        assertEquals(
            ErrorStrings.H5P_PACKAGE_NOT_A_ZIP,
            H5pImportFailure.of(lumiAnswered(400, body("unable-to-unzip"))).userMessage
        )
        assertEquals(
            ErrorStrings.H5P_PACKAGE_MISSING_LIBRARY,
            messageFor(body("package-validation-failed", missingLibrary, missingLibrary))
        )
        assertEquals(
            ErrorStrings.H5P_PACKAGE_FILE_TYPE_NOT_ALLOWED,
            messageFor(body("package-validation-failed", notInWhitelist))
        )
    }

    @Test
    fun `mixed, other or no findings are just an invalid package`() {
        for (body in listOf(
            body("package-validation-failed", missingLibrary, notInWhitelist),
            body("package-validation-failed", "api-version-unsupported" to "{}"),
            body("package-validation-failed"),
            "package-validation-failed:not-in-whitelist",
            "[1, 2]",
            "{broken"
        )) {
            assertEquals(ErrorStrings.H5P_PACKAGE_INVALID, messageFor(body), body)
        }
    }

    @Test
    fun `a size finding names which number is the limit`() {
        val failure = H5pImportFailure.of(
            lumiAnswered(413, body("package-validation-failed", "total-size-too-large" to """{"max": "1 GB", "used": "1.38 GB"}"""))
        )

        assertEquals(ErrorStrings.H5P_PACKAGE_TOO_LARGE, failure.userMessage)
        assertEquals("total-size-too-large: max=1 GB, used=1.38 GB", failure.detail)
    }

    @Test
    fun `the detail summarises the findings`() {
        val failure = H5pImportFailure.of(
            lumiAnswered(422, body("package-validation-failed", missingLibrary, notInWhitelist, "other" to "{}"))
        )

        assertEquals(
            "missing-required-library: library=H5P.InteractiveVideo-1.26; not-in-whitelist: filename=content/images/a.svg; other",
            failure.detail
        )
    }

    @Test
    fun `without findings the detail is lumi's message, its error id or the raw body`() {
        assertEquals("msg", H5pImportFailure.of(lumiAnswered(503, body("some-id"))).detail)
        assertEquals("some-id", H5pImportFailure.of(lumiAnswered(422, """{"errorId": "some-id"}""")).detail)
        assertEquals("plain text", H5pImportFailure.of(lumiAnswered(422, "plain text")).detail)
    }

    @Test
    fun `a long summary is cut too`() {
        val findings = Array(40) { notInWhitelist }

        assertEquals(500, H5pImportFailure.of(lumiAnswered(422, body("x", *findings))).detail?.length)
    }

    @Test
    fun `operational failures of lumi keep the generic message`() {
        for (status in listOf(500, 503, 504, 507)) {
            val failure = H5pImportFailure.of(lumiAnswered(status, "boom"))

            assertEquals(ErrorStrings.GENERIC_CONVERSION_ERROR, failure.userMessage, "status $status")
            assertFalse(failure.packageProblem, "status $status")
            assertEquals(status, failure.status)
        }
    }

    @Test
    fun `an answer from lumi is found behind wrapping exceptions`() {
        val wrapped = RuntimeException("wrapper", IllegalStateException("inner", lumiAnswered(413)))

        assertEquals(ErrorStrings.H5P_PACKAGE_TOO_LARGE, H5pImportFailure.of(wrapped).userMessage)
    }

    @Test
    fun `failures without an answer from lumi are generic`() {
        for (exception in listOf<Throwable>(
            RuntimeException("wrapper", TimeoutException("no answer")),
            java.net.ConnectException("connection refused"),
            NullPointerException()
        )) {
            val failure = H5pImportFailure.of(exception)

            assertEquals(ErrorStrings.GENERIC_CONVERSION_ERROR, failure.userMessage)
            assertFalse(failure.packageProblem)
            assertNull(failure.status)
            assertNull(failure.detail)
        }
    }

    @Test
    fun `lumi's explanation is cut to a sensible length and blank bodies are dropped`() {
        assertEquals(500, H5pImportFailure.of(lumiAnswered(422, "x".repeat(5_000))).detail?.length)
        assertNull(H5pImportFailure.of(lumiAnswered(422, "   ")).detail)
    }
}
