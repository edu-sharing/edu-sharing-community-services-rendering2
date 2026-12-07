package org.edu_sharing.rendering.modules.eduhtml

import org.edu_sharing.rendering.modules.ModuleTypeDefinition
import org.edu_sharing.rendering.modules.ModuleTypeMapper
import org.springframework.stereotype.Component

@Component
class EduHtmlRenderModuleTypeMapper(
    private val eduHtmlRenderModule: EduHtmlRenderModule
) : ModuleTypeMapper {

    override fun moduleTypeAssociations() =
        listOf(ModuleTypeDefinition(resourceType = "eduhtml") to eduHtmlRenderModule)

    /**
     * SCORM / Common Cartridge packages are often plain HTML packages. Without an activated SCORM (Moodle)
     * module they are rendered as eduhtml, as the legacy rendering did (`ESModule::setModuleByResource`).
     */
    override fun fallbackModuleTypeAssociations() =
        EduHtmlService.SCORM_RESOURCE_TYPES.map { ModuleTypeDefinition(resourceType = it) to eduHtmlRenderModule }
}
