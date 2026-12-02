package org.edu_sharing.rendering.security

import jakarta.servlet.http.HttpSession
import org.edu_sharing.rendering.core.exception.ObjectTypeNotSupportedException
import org.edu_sharing.rendering.modules.ModuleRegistry
import org.edu_sharing.rendering.modules.RenderModule
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.time.LocalDateTime

/**
 * Session attribute prefix of a node permission: one attribute per node, `nodePermission:<nodeId>`.
 *
 * The session lives in Redis (Spring Session): every request works on its own copy of it and writes
 * back the attributes it set when its response is committed. With all permissions in one list
 * attribute, a request that had read the list before a parallel render call saved a new permission
 * wrote the stale list back and erased that permission, and the browser got 403 for the node's
 * assets. With one attribute per node, a request only writes the permissions it changed.
 */
internal const val NODE_PERMISSION_PREFIX = "nodePermission:"

/** A check renews a permission's last access, but saves it at most this often. */
private const val ACCESS_REFRESH_INTERVAL_SECONDS = 1L

@Component
class NodePermissionSessionContextRepository(
    @Value($$"${app.session.nodePermissionExpirationTime}")
    private val nodePermissionExpirationTime: Long,
    private val renderModuleRegistry: ModuleRegistry,
    private val nodeSessionContextRepository: NodeSessionContextRepository
) {

    private val log = LoggerFactory.getLogger(javaClass)

    private fun getExpirationTime(nodePermission: NodePermission): Long {
        val node = nodeSessionContextRepository.getNode(nodePermission.nodeId) ?: return nodePermissionExpirationTime
        val renderModule = try {
            renderModuleRegistry.getRenderModule<RenderModule>(node)
        } catch (e: ObjectTypeNotSupportedException) {
            log.debug("No render module for node '{}', using default node permission expiration time", nodePermission.nodeId)
            return nodePermissionExpirationTime
        }
        return renderModule.getNodePermissionExpirationTime() ?: nodePermissionExpirationTime
    }

    private fun getSession(createSession: Boolean): HttpSession? {
        return (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request.getSession(
            createSession
        )
    }

    private fun key(nodeId: String) = NODE_PERMISSION_PREFIX + nodeId

    private fun readNodePermission(session: HttpSession, attributeName: String): NodePermission? {
        val value = session.getAttribute(attributeName) ?: return null
        if (value !is NodePermission) {
            log.warn(
                "{} did not contain a NodePermission but contained: '{}'; are you improperly modifying the HttpSession directly (you should always use NodePermissionSessionContextRepository) or using the HttpSession attribute reserved for this class?",
                attributeName,
                value
            )
            return null
        }
        return value
    }

    /**
     * Removes the node permissions whose lifetime is over, and their nodes. Writes to the session only
     * for those: a request that changes nothing must not write, or it would overwrite what a parallel
     * request saved meanwhile.
     */
    fun validateSessionPermissions() {
        val session = getSession(false) ?: return
        val now = LocalDateTime.now()
        val expiredNodeIds = session.attributeNames.toList()
            .filter { it.startsWith(NODE_PERMISSION_PREFIX) }
            .mapNotNull { name ->
                val nodePermission = readNodePermission(session, name) ?: return@mapNotNull null
                if (!now.isAfter(nodePermission.lastAccessDate.plusSeconds(getExpirationTime(nodePermission)))) {
                    return@mapNotNull null
                }
                session.removeAttribute(name)
                nodePermission.nodeId
            }
        if (expiredNodeIds.isNotEmpty()) {
            log.debug("Expired ${expiredNodeIds.size} node permission(s) from session: $expiredNodeIds")
            nodeSessionContextRepository.removeAll(expiredNodeIds)
        }
    }

    fun saveNodePermission(nodePermission: NodePermission) {
        val session = getSession(true) ?: return
        session.setAttribute(key(nodePermission.nodeId), nodePermission)
    }

    /**
     * Whether the session holds this permission for the node. A check counts as an access and renews
     * the permission's lifetime, so a node in use (a PDF whose pages load while it is read) keeps it.
     */
    fun hasPermission(nodeId: String, permission: String): Boolean {
        val session = getSession(false) ?: run {
            log.debug("Permission check for nodeId=$nodeId: denied (no session)")
            return false
        }
        val nodePermission = findNodePermission(session, nodeId) ?: run {
            log.debug("Permission check for nodeId=$nodeId: denied (no permission in session)")
            return false
        }
        val now = LocalDateTime.now()
        if (nodePermission.lastAccessDate.plusSeconds(ACCESS_REFRESH_INTERVAL_SECONDS).isBefore(now)) {
            session.setAttribute(key(nodePermission.nodeId), nodePermission.copy(lastAccessDate = now))
        }
        val result = nodePermission.hasPermission(permission)
        log.debug("Permission check for nodeId=$nodeId, permission=$permission: ${if (result) "allowed" else "denied"}")
        return result
    }

    fun getNodePermission(nodeId: String): NodePermission? {
        val session = getSession(false) ?: return null
        return findNodePermission(session, nodeId)
    }

    /**
     * Permissions are stored under the id the repository issued the JWT for — for collection
     * references that is the reference id, while the reference's assets and jobs are keyed by
     * the original node's id. On a direct miss, resolve the original id through the signed
     * reference node in the session and answer with the reference's permissions.
     */
    private fun findNodePermission(session: HttpSession, nodeId: String): NodePermission? {
        readNodePermission(session, key(nodeId))?.let { return it }
        val referenceNode = nodeSessionContextRepository.getNode(nodeId) ?: return null
        if (referenceNode.ref.id == nodeId) return null
        log.debug("Resolved nodeId=$nodeId to collection reference ${referenceNode.ref.id} for permission lookup")
        return readNodePermission(session, key(referenceNode.ref.id))
    }
}
