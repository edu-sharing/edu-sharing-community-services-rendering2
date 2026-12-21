package org.edu_sharing.rendering.modules

/**
 * A module that claims nodes by the content of their `ccm:wwwurl` link instead of a static
 * [ModuleTypeDefinition]. The needle is configured per repository (module credentials), so it cannot be
 * part of a [ModuleTypeMapper]. [ModuleRegistry.getRenderModule] checks these modules before the static chain.
 */
interface WwwUrlMatchingModule : RenderModule {
    /**
     * The substring a `ccm:wwwurl` has to contain for this module to handle the node, or null when the module
     * is not activated for [repoId] or has no (non-blank) needle there.
     */
    fun wwwUrlNeedle(repoId: String): String?
}
