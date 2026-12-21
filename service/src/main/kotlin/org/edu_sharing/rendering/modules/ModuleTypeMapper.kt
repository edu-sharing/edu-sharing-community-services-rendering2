package org.edu_sharing.rendering.modules

interface ModuleTypeMapper {
    fun moduleTypeAssociations() : List<Pair<ModuleTypeDefinition, RenderModule>>

    /**
     * Associations that only apply when the primary module for the same key is missing or rejected by the
     * caller's module filter (typically: an optional module that is not activated for the repository).
     * Mirrors the legacy rendering, which rendered `ADL SCORM` with the `html` module when no SCORM/Moodle
     * module was configured. Only [ModuleTypeDefinition.resourceType] keys are supported.
     */
    fun fallbackModuleTypeAssociations(): List<Pair<ModuleTypeDefinition, RenderModule>> = emptyList()
}
