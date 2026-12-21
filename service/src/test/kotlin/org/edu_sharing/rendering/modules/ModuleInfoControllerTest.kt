package org.edu_sharing.rendering.modules

import com.ninjasquad.springmockk.MockkBean
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.test.web.servlet.MockMvc

@WebMvcTest(ModuleInfoController::class, excludeAutoConfiguration = [SecurityAutoConfiguration::class])
class ModuleInfoControllerTest(@param:Autowired val mockMvc: MockMvc) {

    @MockkBean
    lateinit var moduleRegistry: ModuleRegistry

    private val registryTestClass = ModuleRegistryTest()

    /*@Test
    fun testGetModulesInfoReturnsAllRegisteredTypes() {
        // Arrange
        registryTestClass.setUp()
        every { moduleRegistry.getModuleTypeMapperList() } returns registryTestClass.underTest.getModuleTypeMapperList()

        // Act
        val result = mockMvc.perform(get("/info/modules"))
            .andExpect(status().isOk)
            .andReturn()

        // Assert
        val json = result.response.contentAsString
        val typeToken = object : TypeToken<List<RenderModuleInfo>>() {}.type
        val returnList = Gson().fromJson<List<RenderModuleInfo>>(json, typeToken)

        assert(returnList.size == 3)

        val typeModuleEntry = returnList.firstOrNull {it.name == "typeModule"}
        assert(typeModuleEntry != null)
        assert(typeModuleEntry?.typeMapping?.type == "file-any")
        assert(typeModuleEntry?.typeMapping?.mimeTypeSuffix == null)
        assert(typeModuleEntry?.typeMapping?.mimeTypePrefix == null)

        val mimeTypeModuleEntry = returnList.firstOrNull {it.name == "suffixModule"}
        assert(mimeTypeModuleEntry != null)
        assert(mimeTypeModuleEntry?.typeMapping?.type == null)
        assert(mimeTypeModuleEntry?.typeMapping?.mimeTypePrefix == "prefix-any")
        assert(mimeTypeModuleEntry?.typeMapping?.mimeTypeSuffix == "suffix-with-prefix")

        val prefixTypeModuleEntry = returnList.firstOrNull {it.name == "prefixModule"}
        assert(prefixTypeModuleEntry != null)
        assert(prefixTypeModuleEntry?.typeMapping?.type == null)
        assert(prefixTypeModuleEntry?.typeMapping?.mimeTypePrefix == "prefix-any")
        assert(prefixTypeModuleEntry?.typeMapping?.mimeTypeSuffix == null)
    }*/
}

/** Plain unit test (no Spring context) for the per-repository wwwurl entries of `/public/modules`. */
class ModuleInfoControllerWwwUrlTest {

    private val registrationService = io.mockk.mockk<org.edu_sharing.rendering.edusharingRepo.services.RepositoryRegistrationStorageService>()

    private fun controllerWith(needle: String?): ModuleInfoController {
        io.mockk.every { registrationService.getRegistrationByRepoId("home") } returns java.util.Optional.of(
            org.edu_sharing.rendering.edusharingRepo.entity.RepositoryRegistration(repoId = "home", url = "http://repo", publicKey = "k")
        )
        val module = object : WwwUrlMatchingModule {
            override fun module() = "UNITUBE"
            override fun handle(node: org.edu_sharing.generated.repository.backend.services.rest.client.model.Node) =
                org.edu_sharing.rendering.core.dto.RenderDataResponse(module = "UNITUBE")
            override fun isOptionalModule() = true
            override fun wwwUrlNeedle(repoId: String) = needle
        }
        return ModuleInfoController(ModuleRegistry(emptyList(), listOf(module)), registrationService)
    }

    @org.junit.jupiter.api.Test
    fun listsUnitubeEntryWithNeedleWhenActive() {
        val result = controllerWith("unitube.example").getModulesInfo("home")
        kotlin.test.assertEquals(
            listOf(RenderModuleInfo("UNITUBE", ModuleTypeDefinition(wwwUrlContains = "unitube.example"))),
            result
        )
    }

    @org.junit.jupiter.api.Test
    fun omitsUnitubeEntryWithoutNeedle() {
        kotlin.test.assertEquals(emptyList(), controllerWith(null).getModulesInfo("home"))
    }
}

/** `/public/modules` lists a fallback association only where the primary module is not available. */
class ModuleInfoControllerFallbackTest {

    private val registrationService = io.mockk.mockk<org.edu_sharing.rendering.edusharingRepo.services.RepositoryRegistrationStorageService>()

    private fun stub(name: String) = object : RenderModule {
        override fun module() = name
        override fun handle(node: org.edu_sharing.generated.repository.backend.services.rest.client.model.Node) =
            org.edu_sharing.rendering.core.dto.RenderDataResponse(module = name)
        override fun isOptionalModule() = true
    }

    private val scorm = stub("SCORM")
    private val eduHtml = stub("EDUHTML")
    private val scormType = ModuleTypeDefinition(resourceType = "ADL SCORM")
    private val eduHtmlType = ModuleTypeDefinition(resourceType = "eduhtml")

    private fun modulesFor(vararg optionalModules: String): List<RenderModuleInfo> {
        io.mockk.every { registrationService.getRegistrationByRepoId("home") } returns java.util.Optional.of(
            org.edu_sharing.rendering.edusharingRepo.entity.RepositoryRegistration(
                repoId = "home", url = "http://repo", publicKey = "k", optionalModules = optionalModules.toMutableList()
            )
        )
        val registry = ModuleRegistry(
            listOf(
                object : ModuleTypeMapper {
                    override fun moduleTypeAssociations() = listOf(scormType to scorm)
                },
                object : ModuleTypeMapper {
                    override fun moduleTypeAssociations() = listOf(eduHtmlType to eduHtml)
                    override fun fallbackModuleTypeAssociations() = listOf(scormType to eduHtml)
                },
            )
        )
        return ModuleInfoController(registry, registrationService).getModulesInfo("home")
    }

    @org.junit.jupiter.api.Test
    fun mapsScormToEduHtmlWhenScormIsNotActivated() {
        kotlin.test.assertEquals(
            listOf(RenderModuleInfo("EDUHTML", eduHtmlType), RenderModuleInfo("EDUHTML", scormType)),
            modulesFor("EDUHTML")
        )
    }

    @org.junit.jupiter.api.Test
    fun listsOnlyScormForScormWhenActivated() {
        kotlin.test.assertEquals(
            listOf(RenderModuleInfo("SCORM", scormType), RenderModuleInfo("EDUHTML", eduHtmlType)),
            modulesFor("SCORM", "EDUHTML")
        )
    }

    @org.junit.jupiter.api.Test
    fun listsNoFallbackWhenEduHtmlIsNotActivated() {
        kotlin.test.assertEquals(emptyList(), modulesFor())
    }
}
