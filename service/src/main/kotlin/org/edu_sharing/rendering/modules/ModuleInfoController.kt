package org.edu_sharing.rendering.modules

import org.edu_sharing.rendering.core.annotation.ConditionalOnController
import org.edu_sharing.rendering.edusharingRepo.services.RepositoryRegistrationStorageService
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@ConditionalOnController
@RestController
@RequestMapping("/public/modules")
class ModuleInfoController(
    private val moduleRegistry: ModuleRegistry,
    private val repositoryRegistrationStorageService: RepositoryRegistrationStorageService
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @GetMapping(produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getModulesInfo(@RequestParam repoId: String): List<RenderModuleInfo> {
        log.debug("getModulesInfo requested for repoId='{}'", repoId)
        val repoConfig = repositoryRegistrationStorageService.getRegistrationByRepoId(repoId)
            .orElseThrow {IllegalArgumentException("Unknown repository identifier $repoId provided") }
        val isAvailable: (RenderModule) -> Boolean =
            { !it.isOptionalModule() || repoConfig.optionalModules.contains(it.module()) }
        val mappers = moduleRegistry.getModuleTypeMapperList()
        val primary = mappers
            .flatMap { it.moduleTypeAssociations() }
            .filter { !(it.first.isAllNulls()) && isAvailable(it.second) }
            .map {
                RenderModuleInfo(
                    name = it.second.module(),
                    typeMapping = it.first
                )
            }
        // A fallback stands in only where no available module claims the same key (the registry resolves it
        // the same way); clients index the entries by key, so a key must never be listed twice.
        val fallbacks = mappers
            .flatMap { it.fallbackModuleTypeAssociations() }
            .filter { (typeMapping, module) -> isAvailable(module) && primary.none { it.typeMapping == typeMapping } }
            .map { RenderModuleInfo(name = it.second.module(), typeMapping = it.first) }
        // Per-repository entries of modules that claim nodes by a ccm:wwwurl needle (never exposes credentials besides it)
        val wwwUrlModules = moduleRegistry.getWwwUrlMatchingModules().mapNotNull { module ->
            module.wwwUrlNeedle(repoId)?.let {
                RenderModuleInfo(name = module.module(), typeMapping = ModuleTypeDefinition(wwwUrlContains = it))
            }
        }
        val result = primary + fallbacks + wwwUrlModules
        log.debug("getModulesInfo for repoId='{}' returning {} module(s)", repoId, result.size)
        return result
    }
}
