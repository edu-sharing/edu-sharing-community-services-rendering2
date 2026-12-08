package org.edu_sharing.rendering.security

import jakarta.servlet.http.HttpSession
import org.edu_sharing.generated.repository.backend.services.rest.client.model.Node
import org.edu_sharing.rendering.utils.collectionRefOriginalId
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

/**
 * The nodes rendered in a session, one session attribute per node (`node:<nodeId>`), for the same
 * reason as the node permissions ([NODE_PERMISSION_PREFIX]): a request writes only the nodes it
 * changed, so it cannot erase a node a parallel request saved.
 */
@Component
class NodeSessionContextRepository {

    private val log = LoggerFactory.getLogger(javaClass)

    companion object {
        const val NODE_PREFIX = "node:"
    }

    private fun getSession(createSession: Boolean): HttpSession? {
        return (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request.getSession(
            createSession
        )
    }

    private fun key(nodeId: String) = NODE_PREFIX + nodeId

    fun saveNode(node: Node) {
        val session = getSession(true) ?: return
        session.setAttribute(key(node.ref.id), node)
    }

    private fun readNode(session: HttpSession, attributeName: String): Node? {
        val value = session.getAttribute(attributeName) ?: return null
        if (value !is Node) {
            log.warn(
                "{} did not contain a node but contained: '{}'; are you improperly modifying the HttpSession directly (you should always use NodeSessionContextRepository) or using the HttpSession attribute reserved for this class?",
                attributeName,
                value
            )
            return null
        }
        return value
    }

    fun getNode(nodeId: String): Node? {
        val session = getSession(false) ?: return null

        // nodes are stored under their reference id; assets/jobs of a collection reference
        // are keyed by the original's id, so also resolve via the signed reference node
        val node = readNode(session, key(nodeId))
            ?: session.attributeNames.toList()
                .filter { it.startsWith(NODE_PREFIX) }
                .firstNotNullOfOrNull { name -> readNode(session, name)?.takeIf { it.collectionRefOriginalId() == nodeId } }
        log.debug("Node session cache ${if (node != null) "hit" else "miss"} for nodeId=$nodeId")
        return node
    }

    /** Removes these nodes; writes to the session only for nodes it holds. */
    fun removeAll(nodeIds: List<String>) {
        val session = getSession(false) ?: return
        nodeIds.map(::key)
            .filter { session.getAttribute(it) != null }
            .forEach(session::removeAttribute)
    }
}
