package org.edu_sharing.rendering.modules

data class ModuleTypeDefinition(
    val type: String? = null,
    val mimeTypePrefix: String? = null,
    val mimeTypeSuffix: String? = null,
    val replicationSource: String? = null,
    val resourceType: String? = null,
    val remoteRepositoryType: String? = null,
    /**
     * Only filled per repository by [ModuleInfoController] for the `/public/modules` answer, so a client learns
     * which `ccm:wwwurl` values a [WwwUrlMatchingModule] claims. Static mappers do not set it and the
     * [ModuleRegistry] index ignores it.
     */
    val wwwUrlContains: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as ModuleTypeDefinition

        if (type != other.type) return false
        if (mimeTypePrefix != other.mimeTypePrefix) return false
        if (mimeTypeSuffix != other.mimeTypeSuffix) return false
        if (replicationSource != other.replicationSource) return false
        if (resourceType != other.resourceType) return false
        if (remoteRepositoryType != other.remoteRepositoryType) return false
        if (wwwUrlContains != other.wwwUrlContains) return false

        return true
    }

    override fun hashCode(): Int {
        var result = type?.hashCode() ?: 0
        result = 31 * result + (mimeTypePrefix?.hashCode() ?: 0)
        result = 31 * result + (mimeTypeSuffix?.hashCode() ?: 0)
        result = 31 * result + (replicationSource?.hashCode() ?: 0)
        result = 31 * result + (resourceType?.hashCode() ?: 0)
        result = 31 * result + (remoteRepositoryType?.hashCode() ?: 0)
        result = 31 * result + (wwwUrlContains?.hashCode() ?: 0)
        return result
    }

    fun isAllNulls(): Boolean {
        return this::class.members
            .filterIsInstance<kotlin.reflect.KProperty1<ModuleTypeDefinition, *>>()
            .all { it.get(this) == null }
    }
}
