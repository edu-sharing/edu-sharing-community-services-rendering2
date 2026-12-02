package org.edu_sharing.rendering.security

import io.mockk.every
import io.mockk.mockk
import org.edu_sharing.generated.repository.backend.services.rest.client.model.Node
import org.edu_sharing.generated.repository.backend.services.rest.client.model.NodeRef
import org.edu_sharing.rendering.config.SessionConfig
import org.edu_sharing.rendering.core.exception.ObjectTypeNotSupportedException
import org.edu_sharing.rendering.modules.ModuleRegistry
import org.edu_sharing.rendering.modules.RenderModule
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpSession
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Requests of one browser session that run at the same time, the way Spring Session runs them on
 * Redis: each request loads its own copy of the session's attributes (through the service's Redis
 * serializer) and, when its response is committed, writes back the attributes it set or removed
 * (`SaveMode.ON_SET_ATTRIBUTE`, the default), nothing else.
 *
 * With the permissions and nodes kept in one list attribute each, a request that had loaded the
 * session before a parallel render call saved a new node wrote its stale list back and erased that
 * node; its assets then answered 403 (seen in the Moodle plugin's e2e tests: a page with an image and
 * a PDF, the image's asset request overlapping the PDF's render call).
 */
class ConcurrentSessionRequestsTest {

    private val serializer = SessionConfig()
        .apply { setBeanClassLoader(javaClass.classLoader) }
        .springSessionDefaultRedisSerializer()

    /** The session in Redis: attribute name to serialized value. */
    private val stored = mutableMapOf<String, ByteArray>()

    private val moduleRegistry = mockk<ModuleRegistry>().also {
        every { it.getRenderModule<RenderModule>(any<Node>()) } throws ObjectTypeNotSupportedException()
    }
    private val nodes = NodeSessionContextRepository()
    private val permissions = NodePermissionSessionContextRepository(60, moduleRegistry, nodes)

    @AfterEach
    fun tearDown() = RequestContextHolder.resetRequestAttributes()

    /** A session that records which attributes a request set or removed. */
    private class TrackingSession : MockHttpSession() {
        val changed = mutableSetOf<String>()
        var tracking = false

        override fun setAttribute(name: String, value: Any?) {
            super.setAttribute(name, value)
            if (tracking) changed += name
        }

        override fun removeAttribute(name: String) {
            super.removeAttribute(name)
            if (tracking) changed += name
        }
    }

    /** One request: loads the stored session when created, writes its changes back on [commit]. */
    private inner class Request {
        val session = TrackingSession().apply {
            stored.forEach { (name, bytes) -> setAttribute(name, serializer.deserialize(bytes)) }
            tracking = true
        }

        fun <T> run(block: () -> T): T {
            val request = MockHttpServletRequest()
            request.setSession(session)
            RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))
            try {
                return block()
            } finally {
                RequestContextHolder.resetRequestAttributes()
            }
        }

        fun commit() {
            session.changed.forEach { name ->
                val value = session.getAttribute(name)
                if (value == null) stored.remove(name) else stored[name] = serializer.serialize(value)
            }
        }
    }

    private fun node(id: String) = Node().ref(NodeRef().id(id).repo("repo"))

    private fun permission(id: String, lastAccess: LocalDateTime = LocalDateTime.now()) =
        NodePermission("repo", id, setOf("ReadAll"), lastAccess)

    /** What AuthTokenFilter and RenderController do for a render call with a valid JWT. */
    private fun renderCall(id: String) {
        permissions.validateSessionPermissions()
        permissions.saveNodePermission(permission(id))
        nodes.saveNode(node(id))
    }

    /** What AuthTokenFilter, AssetService and AssetController do for an asset request. */
    private fun assetRequest(id: String): Boolean {
        permissions.validateSessionPermissions()
        return permissions.hasPermission(id, "ReadAll") && nodes.getNode(id) != null
    }

    private fun committed(vararg ids: String) = Request().apply { run { ids.forEach { renderCall(it) } } }.commit()

    @Test
    fun `an asset request during a render call does not erase the rendered node`() {
        committed("image")
        val renderPdf = Request()
        val imageAsset = Request()

        renderPdf.run { renderCall("pdf") }
        assertTrue(imageAsset.run { assetRequest("image") })
        // the render call is saved first, the asset request after it (the order of the failures)
        renderPdf.commit()
        imageAsset.commit()

        assertTrue(Request().run { assetRequest("pdf") }, "the PDF's permission and node survive")
        assertTrue(Request().run { assetRequest("image") })
    }

    @Test
    fun `two render calls at the same time keep both nodes`() {
        committed("image")
        val first = Request()
        val second = Request()

        first.run { renderCall("pdf") }
        second.run { renderCall("h5p") }
        first.commit()
        second.commit()

        assertTrue(Request().run { assetRequest("pdf") })
        assertTrue(Request().run { assetRequest("h5p") })
        assertTrue(Request().run { assetRequest("image") })
    }

    @Test
    fun `a request that only reads writes nothing to the session`() {
        // accessed "just now" whatever this test's speed: a later access within a second renews nothing
        val justNow = LocalDateTime.now().plusMinutes(1)
        Request().apply {
            run {
                listOf("image", "pdf").forEach {
                    permissions.saveNodePermission(permission(it, justNow))
                    nodes.saveNode(node(it))
                }
            }
        }.commit()
        val request = Request()

        assertTrue(request.run { assetRequest("image") })

        assertEquals(emptySet(), request.session.changed)
    }

    @Test
    fun `an access renews the permission of that node only`() {
        // milliseconds only, so the stored date compares equal after the round trip
        val old = LocalDateTime.now().minusSeconds(30).truncatedTo(ChronoUnit.MILLIS)
        Request().apply {
            run {
                permissions.saveNodePermission(permission("pdf", old))
                permissions.saveNodePermission(permission("image", old))
                nodes.saveNode(node("pdf"))
                nodes.saveNode(node("image"))
            }
        }.commit()
        val request = Request()

        assertTrue(request.run { assetRequest("pdf") })
        request.commit()

        assertEquals(setOf(NODE_PERMISSION_PREFIX + "pdf"), request.session.changed)
        val renewed = Request().run { permissions.getNodePermission("pdf") }
        assertNotNull(renewed)
        assertTrue(renewed.lastAccessDate.isAfter(old.plusSeconds(25)))
        assertEquals(old, Request().run { permissions.getNodePermission("image") }?.lastAccessDate)
    }

    @Test
    fun `an expired permission is removed with its node, the others stay`() {
        Request().apply {
            run {
                renderCall("new")
                permissions.saveNodePermission(permission("old", LocalDateTime.now().minusSeconds(61)))
                nodes.saveNode(node("old"))
            }
        }.commit()
        val request = Request()

        assertFalse(request.run { assetRequest("old") })
        request.commit()

        assertEquals(setOf(NODE_PERMISSION_PREFIX + "old", NodeSessionContextRepository.NODE_PREFIX + "old"), request.session.changed)
        Request().run {
            assertNull(permissions.getNodePermission("old"))
            assertNull(nodes.getNode("old"))
            assertTrue(assetRequest("new"))
        }
    }
}
