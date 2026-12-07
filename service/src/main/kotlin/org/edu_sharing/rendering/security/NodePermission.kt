package org.edu_sharing.rendering.security


import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonTypeInfo
import tools.jackson.databind.annotation.JsonSerialize
import java.time.LocalDateTime

@JsonSerialize
@JsonInclude(JsonInclude.Include.NON_EMPTY)
// The Redis session serializer adds the type only to non-final classes (default typing), and a data
// class is final: without this, a NodePermission stored as a session attribute of its own (not inside a
// list) could not be read back.
@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.PROPERTY, property = "@class")
data class NodePermission(
    var repoId: String,
    var nodeId: String,
    var permissions: Set<String>,
    /** The permission's lifetime counts from here; [NodePermissionSessionContextRepository.hasPermission] renews it. */
    var lastAccessDate: LocalDateTime
) {

    fun hasPermission(permission: String) : Boolean = permissions.contains(permission)
}
