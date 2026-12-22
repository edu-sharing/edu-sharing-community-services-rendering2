package org.edu_sharing.rendering.modules.h5p

import org.edu_sharing.rendering.core.ErrorStrings
import org.springframework.web.reactive.function.client.WebClientResponseException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * What a failed call to lumi means for the render job.
 *
 * lumi answers a package it cannot import with a status that says whose fault it is: 413 if the package
 * exceeds a size limit, 400/422 if it is not a valid H5P package. Another attempt cannot change any of that,
 * and it is something the user can act on, so those get their own message. For 400/422 the JSON body
 * (`{message, errorId, findings}`) narrows it down: not a zip, only missing libraries, only disallowed file types;
 * anything else, and a body that is not JSON (older lumi), is just an invalid package. Everything else (503/504/507, a
 * timeout, a connection error, a plain 500) is an operational problem - the user gets the generic message and
 * the details go to the log.
 *
 * The message is a translation key of the repository UI (see [ErrorStrings]).
 */
data class H5pImportFailure(
    val userMessage: String,
    /** The package is to blame, not lumi or the network. */
    val packageProblem: Boolean,
    /** HTTP status of lumi's answer, if there was one. */
    val status: Int?,
    /**
     * lumi's own explanation, if there was one: a summary of its findings, else its message or error id, else
     * the raw response body. At most 500 characters.
     */
    val detail: String?
) {
    companion object {
        private const val MAX_DETAIL = 500
        private const val MAX_CAUSE_DEPTH = 10
        private const val UNABLE_TO_UNZIP = "unable-to-unzip"
        private const val MISSING_LIBRARY = "missing-required-library"
        private const val NOT_IN_WHITELIST = "not-in-whitelist"

        private val jsonMapper = JsonMapper.builder().build()

        fun of(exception: Throwable): H5pImportFailure {
            // Mono.block() wraps checked exceptions (a TimeoutException, say), so look through the causes.
            val response = generateSequence(exception) { it.cause }
                .take(MAX_CAUSE_DEPTH)
                .filterIsInstance<WebClientResponseException>()
                .firstOrNull()
            val status = response?.statusCode?.value()
            val rawBody = response?.responseBodyAsString
            val body = parse(rawBody)
            val detail = (body?.summary() ?: rawBody)?.take(MAX_DETAIL)?.ifBlank { null }
            return when (status) {
                413 -> H5pImportFailure(ErrorStrings.H5P_PACKAGE_TOO_LARGE, true, status, detail)
                400, 422 -> H5pImportFailure(invalidPackageMessage(body), true, status, detail)
                else -> H5pImportFailure(ErrorStrings.GENERIC_CONVERSION_ERROR, false, status, detail)
            }
        }

        private fun invalidPackageMessage(body: LumiError?): String {
            val findingIds = body?.findings.orEmpty().map { it.errorId }.toSet()
            return when {
                body?.errorId == UNABLE_TO_UNZIP -> ErrorStrings.H5P_PACKAGE_NOT_A_ZIP
                findingIds == setOf(MISSING_LIBRARY) -> ErrorStrings.H5P_PACKAGE_MISSING_LIBRARY
                findingIds == setOf(NOT_IN_WHITELIST) -> ErrorStrings.H5P_PACKAGE_FILE_TYPE_NOT_ALLOWED
                else -> ErrorStrings.H5P_PACKAGE_INVALID
            }
        }

        /** lumi's JSON error body; null if there is none or it is something else (plain text of an older lumi). */
        private fun parse(rawBody: String?): LumiError? {
            val root = try {
                rawBody?.let { jsonMapper.readTree(it) }
            } catch (_: JacksonException) {
                null
            }
            if (root == null || !root.isObject) return null
            return LumiError(
                message = root.text("message"),
                errorId = root.text("errorId"),
                findings = root.path("findings").values().map { finding ->
                    Finding(
                        // A finding without an id still counts, so that it cannot narrow the message down.
                        errorId = finding.text("errorId").orEmpty(),
                        // name=value: a size finding has two numbers, and only the name says which is the limit.
                        replacements = finding.path("replacements").properties()
                            .map { (name, value) -> name to value.asString("") }
                            .filter { (_, value) -> value.isNotBlank() }
                            .map { (name, value) -> "$name=$value" }
                    )
                }
            )
        }

        private fun JsonNode.text(field: String): String? = path(field).asString("").ifBlank { null }
    }

    private data class LumiError(val message: String?, val errorId: String?, val findings: List<Finding>) {
        /** E.g. `missing-required-library: library=H5P.Video-1.6; not-in-whitelist: filename=content/images/a.svg`. */
        fun summary(): String? =
            findings.joinToString("; ") { finding ->
                if (finding.replacements.isEmpty()) finding.errorId
                else "${finding.errorId}: ${finding.replacements.joinToString(", ")}"
            }.ifBlank { null } ?: message ?: errorId
    }

    private data class Finding(val errorId: String, val replacements: List<String>)
}
